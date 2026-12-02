"""Plugin inference, sample upload and model metadata for both wire versions."""

from __future__ import annotations

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, PlainTextResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic_core import to_json

from app.auth import Tenant, TenantRegistry
from app.deployments import Deployments
from app.metrics import Metrics
from app.model import ModelRegistry, Scorer, classify, score_batch
from app.quota import QuotaLimiter
from app.schemas import (
    CONTRACT_VERSION,
    ErrorResponse,
    InferenceRequest,
    InferenceRequestV2,
    InferenceResponse,
    InferenceResponseV2,
    ModelMetadata,
    ModelMetadataV2,
    SampleUploadRequest,
    SampleUploadRequestV2,
    SampleUploadResponse,
)
from app.store import RecordingConflict, SampleStore


def _error(code: int, name: str, version: int, *, headers: dict[str, str] | None = None) -> JSONResponse:
    return JSONResponse(
        status_code=code,
        content=ErrorResponse(contract_version=version, error=name).model_dump(),
        headers=headers,
    )


def create_app(
    registry: ModelRegistry | Deployments | None = None,
    scorer: Scorer | None = None,
    tenants: list[Tenant] | None = None,
    store: SampleStore | None = None,
    quota: QuotaLimiter | None = None,
    metrics: Metrics | None = None,
    tenant_store=None,
    admin_router=None,
    console_router=None,
    assets_directory: str | None = None,
) -> FastAPI:
    active_registry = registry if registry is not None else ModelRegistry.with_default_model()
    if scorer is not None and isinstance(active_registry, ModelRegistry):
        model = active_registry.current()
        if model is not None:
            active_registry.set(model, scorer)
    tenant_registry = TenantRegistry(tenants) if tenants is not None else None
    sample_store = store if store is not None else SampleStore()
    active_metrics = metrics if metrics is not None else Metrics()

    app = FastAPI(title="WatchNeko cloud", version=str(CONTRACT_VERSION))
    app.state.store = sample_store

    def authenticate(
        authorization: str | None = Header(default=None),
        x_server_id: str | None = Header(default=None),
    ) -> str:
        if tenant_store is not None:
            scheme, _, token = (authorization or "").partition(" ")
            if scheme.lower() != "bearer" or not token or not x_server_id:
                raise HTTPException(status_code=401, detail="missing credentials")
            tenant_id = tenant_store.authenticate(token, x_server_id)
            if tenant_id is None:
                raise HTTPException(status_code=401, detail="unknown or revoked credentials")
            return tenant_id

        if tenant_registry is None:
            return "local"
        return tenant_registry.authenticate(authorization, x_server_id)

    @app.exception_handler(Exception)
    async def unhandled(request: Request, exc: Exception) -> JSONResponse:
        version = 2 if request.url.path.startswith("/v2/") else 1
        if request.url.path in ("/v1/inference", "/v2/inference"):
            active_metrics.record_error()
        else:
            active_metrics.record_other_error()
        return _error(500, "internal_error", version)

    @app.exception_handler(RecordingConflict)
    @app.exception_handler(RequestValidationError)
    async def invalid_request(request: Request, exc: Exception) -> JSONResponse:
        version = 2 if request.url.path.startswith("/v2/") else 1
        return _error(422, "invalid_request", version)

    def metadata(tenant_id: str, version: int, shadow: bool):
        snapshot = active_registry.snapshot(tenant_id, version, shadow)
        if snapshot is None:
            return _error(404, "no_model", version)
        model = snapshot.model
        fields = dict(
            contract_version=version, model_id=model.model_id, dataset_id=model.dataset_id,
            feature_dimensions=model.feature_dimensions, thresholds=model.thresholds,
        )
        if version == 2:
            return ModelMetadataV2(**fields, deployment_generation=snapshot.generation)
        return ModelMetadata(**fields)

    @app.get("/v1/model", response_model=ModelMetadata)
    def model_v1(shadow: bool = False, tenant_id: str = Depends(authenticate)):
        return metadata(tenant_id, 1, shadow)

    @app.get("/v2/model", response_model=ModelMetadataV2)
    def model_v2(shadow: bool = False, tenant_id: str = Depends(authenticate)):
        return metadata(tenant_id, 2, shadow)

    def infer(payload: InferenceRequest, tenant_id: str, version: int, shadow: bool):
        active_metrics.record_request()
        snapshot = active_registry.snapshot(tenant_id, version, shadow)
        if snapshot is None:
            active_metrics.record_status("no_model")
            return _error(404, "no_model", version)
        denial = quota.consume(tenant_id, len(payload.samples)) if quota is not None else None
        if denial is not None:
            active_metrics.record_status("quota_exceeded")
            return _error(429, "quota_exceeded", version, headers={
                "Retry-After": str(denial.retry_after_seconds),
                "X-WatchNeko-Batch-Limit": str(denial.next_batch_limit),
            })

        model = snapshot.model
        try:
            scores = score_batch(snapshot.scorer, [sample.features for sample in payload.samples])
            if not all(0 <= score <= 1 for score in scores):
                raise ValueError("model produced an invalid score")
            labels = []
            verdicts = []
            for sample, score in zip(payload.samples, scores, strict=True):
                label = classify(score, model.thresholds).value
                labels.append(label)
                verdicts.append({"sample_id": sample.sample_id, "score": float(score), "verdict": label})
        except Exception:
            active_metrics.record_deployment(tenant_id, version, snapshot.generation, shadow, failure=True)
            raise

        active_metrics.record_samples(tenant_id, len(payload.samples))
        if not shadow:
            active_metrics.record_verdicts(labels)
        active_metrics.record_deployment(tenant_id, version, snapshot.generation, shadow, labels=labels)
        if version == 2:
            return Response(
                content=to_json({"contract_version": version, "model_id": model.model_id, "verdicts": verdicts,
                                 "deployment_generation": snapshot.generation}),
                media_type="application/json",
            )
        return InferenceResponse(contract_version=version, model_id=model.model_id, verdicts=verdicts)

    @app.post("/v1/inference", response_model=InferenceResponse)
    def infer_v1(payload: InferenceRequest, shadow: bool = False, tenant_id: str = Depends(authenticate)):
        return infer(payload, tenant_id, 1, shadow)

    @app.post("/v2/inference", response_model=InferenceResponseV2)
    def infer_v2(payload: InferenceRequestV2, shadow: bool = False, tenant_id: str = Depends(authenticate)):
        return infer(payload, tenant_id, 2, shadow)

    @app.get("/metrics", response_class=PlainTextResponse, include_in_schema=False)
    def prometheus_metrics() -> PlainTextResponse:
        active_models = None
        if isinstance(active_registry, Deployments):
            active_models = [
                {"tenant": tenant, "feature_version": str(version), "generation": str(snapshot.generation),
                 "model_id": snapshot.model.model_id, "dataset_id": snapshot.model.dataset_id}
                for (tenant, version), snapshot in sorted(active_registry.active().items())
            ]
        return PlainTextResponse(active_metrics.render(active_models))

    def upload(payload: SampleUploadRequest, tenant_id: str, server_id: str | None, version: int):
        accepted, rejected = sample_store.record(
            tenant_id=tenant_id,
            server_id=server_id or "local",
            session_id=payload.recording_session_id,
            label=payload.label.value,
            samples=[sample.model_dump() for sample in payload.samples],
            feature_version=version,
        )
        return SampleUploadResponse(
            contract_version=version, recording_session_id=payload.recording_session_id,
            accepted=accepted, rejected=rejected,
        )

    @app.post("/v1/samples", response_model=SampleUploadResponse)
    def upload_v1(
        payload: SampleUploadRequest, tenant_id: str = Depends(authenticate),
        x_server_id: str | None = Header(default=None),
    ):
        return upload(payload, tenant_id, x_server_id, 1)

    @app.post("/v2/samples", response_model=SampleUploadResponse)
    def upload_v2(
        payload: SampleUploadRequestV2, tenant_id: str = Depends(authenticate),
        x_server_id: str | None = Header(default=None),
    ):
        return upload(payload, tenant_id, x_server_id, 2)

    @app.delete("/v1/samples/{player_name}")
    def delete_player_samples(player_name: str, tenant_id: str = Depends(authenticate)) -> dict:
        return {
            "contract_version": CONTRACT_VERSION,
            "player_name": player_name,
            "deleted": sample_store.delete_player(tenant_id, player_name),
        }

    if admin_router is not None:
        app.include_router(admin_router)
    if assets_directory is not None:
        app.mount("/admin/assets", StaticFiles(directory=assets_directory), name="admin-assets")
    if console_router is not None:
        app.include_router(console_router)
    return app

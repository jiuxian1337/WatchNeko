"""The wire shapes, transcribed from ``contract/README.md``.

Every model here forbids unknown fields. That is deliberate: the service is the authority on the request
shape, so a plugin that renames a field gets a 422 instead of being silently ignored.
"""

from __future__ import annotations

from enum import Enum
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, FiniteFloat

CONTRACT_VERSION = 1
FEATURE_DIMENSIONS = 22
V2_FEATURE_DIMENSIONS = 34
V2_FEATURE_SCHEMA = "rotation-kinematics-v2"


def feature_dimensions(version: int) -> int:
    return {1: FEATURE_DIMENSIONS, 2: V2_FEATURE_DIMENSIONS}[version]


class VerdictLabel(str, Enum):
    """The only three conclusions the cloud may reach."""

    CHEAT_LIKE = "cheat_like"
    LEGIT_LIKE = "legit_like"
    UNCERTAIN = "uncertain"


class Label(str, Enum):
    """The ground truth of an uploaded batch, fixed when the recording session starts."""

    CHEAT = "cheat"
    LEGIT = "legit"


class Sample(BaseModel):
    """A feature vector plus the identifiers needed to route it and match it back."""

    model_config = ConfigDict(extra="forbid")

    #: A Minecraft name is at most 16 characters; the bound is generous rather than exact because the
    #: field is also what an offline-mode or renamed player ends up as. It exists to stop a caller
    #: sending an unbounded string that would then become a primary key and a console table cell.
    sample_id: str = Field(min_length=1, max_length=200)
    player_name: str = Field(min_length=1, max_length=64)
    features: list[FiniteFloat] = Field(min_length=FEATURE_DIMENSIONS, max_length=FEATURE_DIMENSIONS)


class InferenceRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    contract_version: int
    samples: list[Sample]


class Verdict(BaseModel):
    sample_id: str
    score: float
    verdict: VerdictLabel


class InferenceResponse(BaseModel):
    contract_version: int
    model_id: str
    verdicts: list[Verdict]


class Thresholds(BaseModel):
    """Classification thresholds: score to conclusion. Published with the model they were tuned for."""

    model_config = ConfigDict(extra="forbid", frozen=True)

    cheat_like: float
    legit_like: float


class ModelMetadata(BaseModel):
    contract_version: int
    model_id: str
    dataset_id: str
    feature_dimensions: int
    thresholds: Thresholds


class SampleUploadRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    contract_version: int
    recording_session_id: str
    label: Label
    samples: list[Sample]


class SampleUploadResponse(BaseModel):
    contract_version: int
    recording_session_id: str
    accepted: int
    rejected: int


class ErrorResponse(BaseModel):
    contract_version: int
    error: str


class SampleV2(Sample):
    features: list[FiniteFloat] = Field(min_length=V2_FEATURE_DIMENSIONS, max_length=V2_FEATURE_DIMENSIONS)


class InferenceRequestV2(InferenceRequest):
    contract_version: Literal[2]
    feature_schema: Literal["rotation-kinematics-v2"]
    samples: list[SampleV2]


class SampleUploadRequestV2(SampleUploadRequest):
    contract_version: Literal[2]
    feature_schema: Literal["rotation-kinematics-v2"]
    samples: list[SampleV2]


class InferenceResponseV2(InferenceResponse):
    deployment_generation: int


class ModelMetadataV2(ModelMetadata):
    feature_schema: Literal["rotation-kinematics-v2"] = V2_FEATURE_SCHEMA
    deployment_generation: int

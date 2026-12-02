"""Run dataset preparation and fitting on a single process outside the inference interpreter."""

from __future__ import annotations

import multiprocessing
import sqlite3
from concurrent.futures import ProcessPoolExecutor
from concurrent.futures.process import BrokenProcessPool
from contextlib import closing
from dataclasses import dataclass
from pathlib import Path
from threading import Lock

from app.dataset import dataset_from_labelled_rows
from app.deployments import dataset_was_trained
from app.store import read_labelled_rows, read_training_revision
from app.train import Trainer, TrainedModel, train_model


@dataclass(frozen=True)
class FittedSnapshot:
    revision: int
    model: TrainedModel | None


def _fit_snapshot(database_uri: str, tenant_id: str, version: int, trainer: Trainer) -> FittedSnapshot:
    with closing(sqlite3.connect(database_uri, uri=True)) as connection:
        connection.execute("BEGIN")
        revision = read_training_revision(connection, tenant_id, version)
        rows = read_labelled_rows(connection, tenant_id, version)
        connection.rollback()
        dataset = dataset_from_labelled_rows(rows)
        if not dataset.is_trainable() or dataset_was_trained(connection, tenant_id, version,
                                                             dataset.dataset_id, trainer.name):
            return FittedSnapshot(revision, None)
    return FittedSnapshot(revision, train_model(dataset, trainer))


class TrainingWorker:
    def __init__(self, database_path: str) -> None:
        self._database_uri = Path(database_path).resolve().as_uri() + "?mode=ro"
        self._lock = Lock()
        self._executor: ProcessPoolExecutor | None = None
        self._closed = False

    def fit(self, tenant_id: str, version: int, trainer: Trainer) -> FittedSnapshot:
        with self._lock:
            if self._closed:
                raise RuntimeError("training worker has closed")
            if self._executor is None:
                self._executor = ProcessPoolExecutor(max_workers=1, mp_context=multiprocessing.get_context("spawn"))
            executor = self._executor
            try:
                return executor.submit(_fit_snapshot, self._database_uri, tenant_id, version, trainer).result()
            except BrokenProcessPool:
                self._executor = None
                executor.shutdown()
                raise

    def close(self) -> None:
        with self._lock:
            self._closed = True
            executor, self._executor = self._executor, None
        if executor is not None:
            executor.shutdown()

"""Local reranker: supports CrossEncoder (e.g. BAAI/bge-reranker-base) with embedding+lexical fallback."""

from __future__ import annotations

import logging
import math
from typing import TYPE_CHECKING

import numpy as np

from app.config import settings
from app.services import embedder

if TYPE_CHECKING:
    from sentence_transformers import CrossEncoder

logger = logging.getLogger(__name__)

_CROSS_ENCODER: CrossEncoder | None = None
_RERANK_BACKEND: str = "unknown"


def _ensure_reranker() -> None:
    global _CROSS_ENCODER, _RERANK_BACKEND
    if _RERANK_BACKEND != "unknown":
        return
    if settings.reranker_backend == "none":
        _RERANK_BACKEND = "embedding-fallback"
        return
    try:
        from sentence_transformers import CrossEncoder

        _CROSS_ENCODER = CrossEncoder(settings.reranker_model)
        _RERANK_BACKEND = "cross-encoder"
        logger.info("Loaded reranker model %s", settings.reranker_model)
    except Exception as exc:
        logger.warning("Failed to load cross-encoder reranker, falling back: %s", exc)
        _RERANK_BACKEND = "embedding-fallback"


def _sigmoid(x: float) -> float:
    return 1.0 / (1.0 + math.exp(-max(-20.0, min(20.0, x))))


def _bigram_overlap(query: str, doc: str) -> float:
    q = query.strip().lower()
    d = doc.strip().lower()
    if not q or not d:
        return 0.0
    if len(q) < 2:
        return 1.0 if q in d else 0.0
    q_grams = {q[i : i + 2] for i in range(len(q) - 1)}
    d_grams = {d[i : i + 2] for i in range(len(d) - 1)}
    return len(q_grams & d_grams) / max(1, len(q_grams))


def rerank(query: str, documents: list[str], top_k: int) -> tuple[list[tuple[int, float]], str]:
    _ensure_reranker()
    if not documents:
        return [], _RERANK_BACKEND

    if _CROSS_ENCODER is not None:
        pairs = [(query, doc) for doc in documents]
        raw_scores = _CROSS_ENCODER.predict(pairs)
        scored = [(idx, float(_sigmoid(float(s)))) for idx, s in enumerate(raw_scores)]
    else:
        vectors = embedder.embed_texts([query, *documents])
        q_vec = np.array(vectors[0], dtype=np.float32)
        scored = []
        for idx, doc in enumerate(documents):
            d_vec = np.array(vectors[idx + 1], dtype=np.float32)
            cos = float(np.dot(q_vec, d_vec) / ((np.linalg.norm(q_vec) * np.linalg.norm(d_vec)) + 1e-8))
            lex = _bigram_overlap(query, doc)
            combined = 0.65 * max(0.0, cos) + 0.35 * lex
            scored.append((idx, round(combined, 4)))

    scored.sort(key=lambda item: item[1], reverse=True)
    return scored[: max(1, top_k)], _RERANK_BACKEND

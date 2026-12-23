"""Verify the live OpenAPI 3.1 export preserves Contract A and exposes Extension B analytics."""

from __future__ import annotations

import json
from pathlib import Path

from server.__main__ import export_openapi_schema

REPO_ROOT = Path(__file__).resolve().parents[1]
CHECKED_IN_OPENAPI = REPO_ROOT / "docs" / "openapi.json"


def test_exported_openapi_matches_checked_in_contract(tmp_path: Path) -> None:
    exported_path = export_openapi_schema(tmp_path / "openapi.json")
    exported = json.loads(exported_path.read_text(encoding="utf-8"))
    checked_in = json.loads(CHECKED_IN_OPENAPI.read_text(encoding="utf-8"))

    # Contract A baseline must remain backward compatible: every checked-in path,
    # method, and component schema must still exist in the live export. Extension B
    # additions are validated below and re-exported to docs/openapi.json separately.
    for path, methods in checked_in["paths"].items():
        assert path in exported["paths"], f"Contract A path removed from live export: {path}"
        for method in methods:
            assert method in exported["paths"][path], (
                f"Contract A operation removed from live export: {method.upper()} {path}"
            )
    checked_in_schemas = checked_in["components"]["schemas"]
    exported_schemas = exported["components"]["schemas"]
    for name in checked_in_schemas:
        assert name in exported_schemas, f"Contract A schema removed from live export: {name}"

    paths = exported["paths"]
    template_path = "/api/v1/drafts/{draft_key}/template-preview"
    assert template_path in paths
    assert "post" in paths[template_path]
    for name in (
        "DraftTemplatePreviewRequest",
        "DraftTemplatePreviewResponse",
        "DraftTemplateLockedFields",
    ):
        assert name in exported_schemas
    template_op = paths[template_path]["post"]
    assert template_op["responses"]["200"]["content"]["application/json"]["schema"]["$ref"].endswith(
        "/DraftTemplatePreviewResponse"
    )

    # Extension B: analytics import, query, and read-only suggestions.
    assert "/api/v1/analytics/import" in paths
    assert "post" in paths["/api/v1/analytics/import"]
    assert "/api/v1/analytics" in paths
    assert "get" in paths["/api/v1/analytics"]
    assert "/api/v1/analytics/suggest" in paths
    assert "post" in paths["/api/v1/analytics/suggest"]

    for name in (
        "AnalyticsSnapshotInput",
        "AnalyticsImportRequest",
        "AnalyticsImportResponse",
        "AnalyticsSnapshotOut",
        "AnalyticsEntityAggregate",
        "AnalyticsSuggestion",
        "AnalyticsQueryResponse",
        "AnalyticsSuggestRequest",
        "AnalyticsSuggestResponse",
    ):
        assert name in exported_schemas, f"Missing analytics schema in live export: {name}"

    def _response_ref(method: str, path: str) -> str:
        return paths[path][method]["responses"]["200"]["content"]["application/json"]["schema"]["$ref"]

    assert _response_ref("post", "/api/v1/analytics/import").endswith(
        "/AnalyticsImportResponse"
    )
    assert _response_ref("get", "/api/v1/analytics").endswith("/AnalyticsQueryResponse")
    assert _response_ref("post", "/api/v1/analytics/suggest").endswith(
        "/AnalyticsSuggestResponse"
    )

package io.muzimi.studio.shared.net

import io.ktor.http.HttpMethod
import io.muzimi.studio.shared.pipeline.CollectAction

/**
 * One Contract A operation. `requiresAuth` mirrors docs/api.md section 2:
 * every route under `/api/v1/` except `GET /api/v1/health` requires Bearer auth.
 */
data class ApiRoute(
    val method: HttpMethod,
    val path: String,
    val requiresAuth: Boolean,
)

/**
 * Static route table checked by `:shared:verifyApiContract` against
 * `docs/openapi.json`. Keep each `ApiRoute(...)` entry on one line.
 */
object ApiRoutes {
    val all: List<ApiRoute> = listOf(
        ApiRoute(HttpMethod.Get, "/api/v1/health", false),
        ApiRoute(HttpMethod.Get, "/api/v1/status", true),
        ApiRoute(HttpMethod.Get, "/api/v1/workflows", true),
        ApiRoute(HttpMethod.Post, "/api/v1/workflows", true),
        ApiRoute(HttpMethod.Get, "/api/v1/workflows/{workflow_id}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/workflows/{workflow_id}/confirm", true),
        ApiRoute(HttpMethod.Post, "/api/v1/workflows/{workflow_id}/retry", true),
        ApiRoute(HttpMethod.Get, "/api/v1/publications", true),
        ApiRoute(HttpMethod.Get, "/api/v1/publications/{publication_id}/media/{index}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/publications/{publication_id}/reconcile", true),
        ApiRoute(HttpMethod.Get, "/api/v1/ideas", true),
        ApiRoute(HttpMethod.Post, "/api/v1/ideas", true),
        ApiRoute(HttpMethod.Patch, "/api/v1/ideas/{idea_id}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/transfers", true),
        ApiRoute(HttpMethod.Get, "/api/v1/transfers/{transfer_id}", true),
        ApiRoute(HttpMethod.Put, "/api/v1/transfers/{transfer_id}/files/{index}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/transfers/{transfer_id}/complete", true),
        ApiRoute(HttpMethod.Delete, "/api/v1/transfers/{transfer_id}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/pipeline/collect/upload", true),
        ApiRoute(HttpMethod.Post, "/api/v1/pipeline/collect/{action}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/pipeline/convert", true),
        ApiRoute(HttpMethod.Post, "/api/v1/pipeline/tag", true),
        ApiRoute(HttpMethod.Post, "/api/v1/pipeline/pack/plan", true),
        ApiRoute(HttpMethod.Post, "/api/v1/pipeline/draft/build", true),
        ApiRoute(HttpMethod.Get, "/api/v1/jobs", true),
        ApiRoute(HttpMethod.Get, "/api/v1/jobs/{job_id}", true),
        ApiRoute(HttpMethod.Get, "/api/v1/jobs/{job_id}/events", true),
        ApiRoute(HttpMethod.Post, "/api/v1/jobs/{job_id}/cancel", true),
        ApiRoute(HttpMethod.Get, "/api/v1/media/drafts/{draft_key}/{asset}", true),
        ApiRoute(HttpMethod.Get, "/api/v1/media/stickers/{sticker_id}", true),
        ApiRoute(HttpMethod.Get, "/api/v1/drafts", true),
        ApiRoute(HttpMethod.Get, "/api/v1/drafts/{draft_key}", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/submit", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/reject", true),
        ApiRoute(HttpMethod.Put, "/api/v1/drafts/{draft_key}/copy", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/revise-copy", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/rebuild-preview", true),
        ApiRoute(HttpMethod.Get, "/api/v1/drafts/{draft_key}/revisions", true),
        ApiRoute(HttpMethod.Get, "/api/v1/drafts/{draft_key}/events", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/revisions/{revision_id}/restore", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/publish", true),
        ApiRoute(HttpMethod.Post, "/api/v1/drafts/{draft_key}/template-preview", true),
        ApiRoute(HttpMethod.Get, "/api/v1/packs", true),
        ApiRoute(HttpMethod.Get, "/api/v1/packs/export/csv", true),
        ApiRoute(HttpMethod.Get, "/api/v1/packs/{pack_id}", true),
        ApiRoute(HttpMethod.Patch, "/api/v1/packs/{pack_id}/items", true),
        ApiRoute(HttpMethod.Post, "/api/v1/packs/{pack_id}/sync", true),
        ApiRoute(HttpMethod.Post, "/api/v1/packs/{pack_id}/reconcile", true),
        ApiRoute(HttpMethod.Get, "/api/v1/stickers", true),
        ApiRoute(HttpMethod.Patch, "/api/v1/stickers/{item_key}/tags", true),
        ApiRoute(HttpMethod.Post, "/api/v1/analytics/import", true),
        ApiRoute(HttpMethod.Get, "/api/v1/analytics", true),
        ApiRoute(HttpMethod.Post, "/api/v1/analytics/suggest", true),
    )

    private val byMethod: Map<HttpMethod, List<List<String>>> = all.groupBy { it.method }.mapValues { (_, routes) ->
        routes.map { it.path.trim('/').split('/') }
    }

    /** Matches a concrete, already path-encoded API path to a Contract A route. */
    fun match(method: HttpMethod, concretePath: String): ApiRoute? {
        val segments = concretePath.trim('/').split('/')
        val candidates = byMethod[method] ?: return null
        val template = candidates.firstOrNull { pattern ->
            pattern.size == segments.size && pattern.indices.all { index ->
                val part = pattern[index]
                val isParam = part.startsWith("{") && part.endsWith("}")
                isParam || part == segments[index]
            }
        } ?: return null
        return all.firstOrNull { it.method == method && it.path == "/" + template.joinToString("/") }
    }

    /** Builds a concrete path from a route template, encoding each path variable as one segment. */
    fun path(template: String, vararg args: Pair<String, String>): String {
        var result = template
        args.forEach { (name, value) ->
            result = result.replace("{$name}", encodePathSegment(value))
        }
        if (result.contains('{') || result.contains('}')) {
            throw ApiRequestException("缺少路径参数：$template")
        }
        return result
    }

    fun healthPath(): String = "/api/v1/health"
    fun statusPath(): String = "/api/v1/status"
    fun draftsPath(): String = "/api/v1/drafts"
    fun draftPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}", "draft_key" to draftKey)
    fun submitPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/submit", "draft_key" to draftKey)
    fun rejectPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/reject", "draft_key" to draftKey)
    fun copyPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/copy", "draft_key" to draftKey)
    fun reviseCopyPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/revise-copy", "draft_key" to draftKey)
    fun rebuildPreviewPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/rebuild-preview", "draft_key" to draftKey)
    fun revisionsPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/revisions", "draft_key" to draftKey)
    fun restoreRevisionPath(draftKey: String, revisionId: Int): String =
        path("/api/v1/drafts/{draft_key}/revisions/{revision_id}/restore", "draft_key" to draftKey, "revision_id" to revisionId.toString())
    fun publishPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/publish", "draft_key" to draftKey)
    fun templatePreviewPath(draftKey: String): String =
        path("/api/v1/drafts/{draft_key}/template-preview", "draft_key" to draftKey)
    fun eventsPath(draftKey: String): String = path("/api/v1/drafts/{draft_key}/events", "draft_key" to draftKey)
    fun packsPath(): String = "/api/v1/packs"
    fun packPath(packId: String): String = path("/api/v1/packs/{pack_id}", "pack_id" to packId)
    fun packItemsPath(packId: String): String = path("/api/v1/packs/{pack_id}/items", "pack_id" to packId)
    fun packSyncPath(packId: String): String = path("/api/v1/packs/{pack_id}/sync", "pack_id" to packId)
    fun packCsvPath(): String = "/api/v1/packs/export/csv"
    fun stickersPath(): String = "/api/v1/stickers"
    fun stickerTagsPath(itemKey: String): String =
        path("/api/v1/stickers/{item_key}/tags", "item_key" to itemKey)
    fun analyticsPath(): String = "/api/v1/analytics"
    fun analyticsImportPath(): String = "/api/v1/analytics/import"
    fun analyticsSuggestPath(): String = "/api/v1/analytics/suggest"
    fun transfersPath(): String = "/api/v1/transfers"
    fun transferPath(transferId: String): String =
        path("/api/v1/transfers/{transfer_id}", "transfer_id" to transferId)
    fun transferFileChunkPath(transferId: String, index: Int): String =
        path("/api/v1/transfers/{transfer_id}/files/{index}", "transfer_id" to transferId, "index" to index.toString())
    fun transferCompletePath(transferId: String): String =
        path("/api/v1/transfers/{transfer_id}/complete", "transfer_id" to transferId)
    fun collectUploadPath(): String = "/api/v1/pipeline/collect/upload"
    fun collectActionPath(action: CollectAction): String =
        path("/api/v1/pipeline/collect/{action}", "action" to action.wire)
    fun convertPath(): String = "/api/v1/pipeline/convert"
    fun tagPath(): String = "/api/v1/pipeline/tag"
    fun packPlanPath(): String = "/api/v1/pipeline/pack/plan"
    fun draftBuildPath(): String = "/api/v1/pipeline/draft/build"
    fun jobsPath(): String = "/api/v1/jobs"
    fun jobPath(jobId: String): String = path("/api/v1/jobs/{job_id}", "job_id" to jobId)
    fun jobEventsPath(jobId: String): String = path("/api/v1/jobs/{job_id}/events", "job_id" to jobId)
    fun jobCancelPath(jobId: String): String = path("/api/v1/jobs/{job_id}/cancel", "job_id" to jobId)
}

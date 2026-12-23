package io.muzimi.studio.shared.upload

/** Reads a picked stream incrementally and returns its lowercase SHA-256 hex digest. */
internal expect fun sha256Upload(file: UploadFile): String

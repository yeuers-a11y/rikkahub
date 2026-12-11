package me.rerere.rikkahub.data.ai.tools

/**
 * 校验并规范化代码模式 `show_image` / `emit_file` 请求的路径，拦截 `..` 路径穿越逃出 `workspaceDir`。
 */
internal fun resolveAndValidateWorkspaceEmitPath(
    rawPath: String,
    workspaceDir: String,
    cwd: String,
): Result<String> {
    val trimmed = rawPath.replace('\\', '/').trim()
    if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("path is required"))
    if ('\u0000' in trimmed) return Result.failure(IllegalArgumentException("path contains invalid NUL character"))

    val normalizedRoot = normalizePosixPath(workspaceDir.replace('\\', '/').trim())
    if (normalizedRoot.isEmpty() || !normalizedRoot.startsWith("/")) {
        return Result.failure(IllegalArgumentException("workspace directory is unavailable"))
    }

    val combined = if (trimmed.startsWith("/")) {
        trimmed
    } else {
        val cleanCwd = cwd.replace('\\', '/').trim().trim('/')
        val base = if (cleanCwd.isEmpty()) normalizedRoot else "$normalizedRoot/$cleanCwd"
        "$base/$trimmed"
    }
    val resolved = normalizePosixPath(combined)

    val withinWorkspace = if (normalizedRoot == "/") {
        resolved.startsWith("/") && resolved != "/"
    } else {
        resolved.startsWith("$normalizedRoot/")
    }
    if (!withinWorkspace) {
        return Result.failure(
            SecurityException("Path '$rawPath' escapes workspace directory '$normalizedRoot' and is blocked.")
        )
    }
    return Result.success(resolved)
}

private fun normalizePosixPath(path: String): String {
    val segments = ArrayDeque<String>()
    for (part in path.split('/')) {
        when {
            part.isEmpty() || part == "." -> Unit
            part == ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(part)
        }
    }
    return "/" + segments.joinToString("/")
}

internal val ALLOWED_EMIT_IMAGE_EXTENSIONS: Set<String> = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
internal const val MAX_EMIT_IMAGE_BYTES: Long = 10L * 1024 * 1024
internal const val MAX_EMIT_FILE_BYTES: Long = 50L * 1024 * 1024

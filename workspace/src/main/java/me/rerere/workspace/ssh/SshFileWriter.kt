package me.rerere.workspace.ssh

import me.rerere.workspace.shellQuote
import java.io.IOException

private const val EXIT_INCOMPLETE = 5
private const val EXIT_ALREADY_EXISTS = 17
private const val EXIT_NOT_A_FILE = 21

// 上传按每秒至少 64 KB 估计, 基础时间留给打开 channel 和在服务器上替换文件
private const val WRITE_BASE_TIMEOUT_MS = 30_000L
private const val MIN_UPLOAD_BYTES_PER_MS = 64

/**
 * 在服务器上写文件的脚本, 参数: 目标的绝对路径、内容的字节数、是否允许覆盖。内容从 stdin 读, 最后一行输出写完的时间 (秒)。
 *
 * 内容完整收到临时文件里之后才动目标文件: 传到一半断线时, 脚本只会看到 stdin 提前结束, 所以要核对字节数。
 * 替换用 rename, 一步到位, 权限和属主沿用原文件; 换成新文件会改变属主, 或者没有权限在那个目录里新建文件时, 才直接写进原文件。
 */
private val WRITE_SCRIPT = $$"""
    dst=$1
    owner() { ls -ldn "$1" | awk '{ print $3 ":" $4; exit }'; }

    # 写软链就是写它指向的文件, 直接 rename 会把链接本身换成普通文件
    in_place=
    if [ -L "$dst" ]; then
      real=$(realpath "$dst" 2>/dev/null) || real=$(readlink -f "$dst" 2>/dev/null)
      if [ -n "$real" ]; then dst=$real; else in_place=1; fi
    fi
    if [ -e "$dst" ]; then
      [ "$3" = 1 ] || exit 17
      [ -f "$dst" ] || exit 21
    fi

    dir=$(dirname "$dst")
    tmp=$dir/.rikkahub-$$.tmp
    src=$(mktemp "${TMPDIR:-/tmp}/rikkahub-write.XXXXXX") || exit 1
    trap 'rm -f "$src" "$tmp"' EXIT
    trap 'exit 1' HUP INT TERM
    cat > "$src" || exit 1
    [ "$(wc -c < "$src")" -eq "$2" ] || exit 5

    if [ -e "$dst" ] && [ -z "$in_place" ]; then
      if [ -w "$dir" ]; then
        cp -p "$dst" "$tmp" || exit 1
        [ "$(owner "$dst")" = "$(owner "$tmp")" ] || in_place=1
      else
        in_place=1
      fi
    fi
    if [ -n "$in_place" ]; then
      cat "$src" > "$dst" || exit 1
    else
      mkdir -p "$dir" && cat "$src" > "$tmp" && mv -f "$tmp" "$dst" || exit 1
    fi
    date +%s
""".trimIndent()

/**
 * 写入文件, 父目录不存在时自动创建。内容没传完就断线或被取消时, 原来的内容不受影响。
 *
 * @return 写完时服务器上的时间 (毫秒)
 */
internal fun SshConnection.writeFile(
    path: String,
    bytes: ByteArray,
    overwrite: Boolean,
    displayPath: String,
): Long {
    val command = listOf(shell, "-c", WRITE_SCRIPT, "rikkahub", path, "${bytes.size}", if (overwrite) "1" else "0")
        .joinToString(" ") { it.shellQuote() }
    val result = exec(command, WRITE_BASE_TIMEOUT_MS + bytes.size / MIN_UPLOAD_BYTES_PER_MS, stdin = bytes)
    if (result.timedOut) throw IOException("Timed out writing $displayPath")
    return when (result.exitCode) {
        0 -> result.stdout.trim().lines().last().toLongOrNull()?.times(1_000L) ?: System.currentTimeMillis()
        EXIT_ALREADY_EXISTS -> throw IllegalArgumentException("File already exists: $displayPath")
        EXIT_NOT_A_FILE -> throw IllegalArgumentException("Path is not a file: $displayPath")
        // 没有退出码说明连接在命令结束之前就断了
        EXIT_INCOMPLETE, -1 -> throw IOException("SSH connection was lost while writing $displayPath")
        else -> throw IOException(
            "Failed to write $displayPath: ${result.stderr.trim().ifEmpty { "exit code ${result.exitCode}" }}"
        )
    }
}

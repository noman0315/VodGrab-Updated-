package com.example.util

import java.util.Locale
import java.util.regex.Pattern

object Formatters {
    private val URL_PATTERN = Pattern.compile(
        "https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+",
        Pattern.CASE_INSENSITIVE
    )

    fun extractFirstUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val matcher = URL_PATTERN.matcher(raw)
        return if (matcher.find()) matcher.group()?.trim() else null
    }

    fun isValidVideoUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase(Locale.US)
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return false
        return trimmed.contains("twitch.tv") ||
            trimmed.contains("clips.twitch.tv") ||
            trimmed.contains("kick.com") ||
            trimmed.contains(".mp4") ||
            trimmed.contains(".m3u8") ||
            trimmed.contains(".webm") ||
            trimmed.contains(".mkv") ||
            trimmed.contains("video") ||
            trimmed.contains("clip") ||
            trimmed.contains("youtu")
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    fun formatDuration(totalSeconds: Long): String {
        if (totalSeconds <= 0L) return "00:00"
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun parseTimeToSeconds(input: String): Long? {
        val parts = input.trim().split(":").map { it.toLongOrNull() ?: return null }
        val result = when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            1 -> parts[0]
            else -> null
        }
        return result?.takeIf { it >= 0 }
    }

    fun formatViews(count: Long): String {
        return when {
            count >= 1_000_000 -> String.format(Locale.US, "%.1fM views", count / 1_000_000.0)
            count >= 1_000 -> String.format(Locale.US, "%.1fK views", count / 1_000.0)
            else -> "$count views"
        }
    }

    fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._\\- ]"), "")
            .trim()
            .replace(Regex("\\s+"), "_")
            .take(64)
            .ifBlank { "vodgrab_video" }
    }
}

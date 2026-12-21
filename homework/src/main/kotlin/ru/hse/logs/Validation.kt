package ru.hse.logs

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.time.Duration

internal fun validateNames(names: List<String>, label: String) {
    val unique = mutableSetOf<String>()
    for (name in names) {
        require(name.isNotBlank()) { "$label: имя не может быть пустым" }
        require(unique.add(name)) { "$label: повторяется имя '$name'" }
    }
}

internal fun requirePositiveInterval(value: Duration, label: String) {
    require(value.isFinite() && value.isPositive()) { "$label: требуется положительный конечный интервал" }
}

internal fun configuredPath(text: String?, label: String): Path {
    require(!text.isNullOrBlank()) { "$label: требуется путь к файлу" }
    return try {
        resolvedPath(Path.of(text).toAbsolutePath())
    } catch (failure: Exception) {
        throw IllegalArgumentException("$label: некорректный путь '$text'", failure)
    }
}

private fun resolvedPath(path: Path, followed: Set<Path> = emptySet()): Path = try {
    path.toRealPath()
} catch (missing: NoSuchFileException) {
    val parent = path.parent ?: throw missing
    val candidate = resolvedPath(parent, followed).resolve(path.fileName).normalize()
    if (Files.isSymbolicLink(candidate)) {
        require(candidate !in followed) { "Циклическая символическая ссылка '$candidate'" }
        val target = candidate.parent.resolve(Files.readSymbolicLink(candidate))
        resolvedPath(target, followed + candidate)
    } else {
        candidate
    }
}

internal fun samePath(first: Path, second: Path): Boolean =
    first == second || (
        Files.exists(first, NOFOLLOW_LINKS) && Files.exists(second, NOFOLLOW_LINKS) && Files.isSameFile(first, second)
    )

package com.wangzan101.mika.core.prompt

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 随 App 发布的提示词,都在资源目录 prompts/ 下,分层见 prompts/README.md:
 * system/ 身份(L0)、capabilities/ 各能力一段(L1)、tools/ 每个工具的说明、feedback/ 工具与主循环给模型的反馈、
 * roles/ 内部角色(列标准、核查、描述、定位……)。
 * 文字里的 {{name}} 由调用方填;漏填的直接报错,不把占位符发给模型。
 */
object Prompts {
    private val cache = ConcurrentHashMap<String, String>()

    /**
     * Overlay opcional de prompts actualizados remotamente (ver ContentUpdates no módulo app):
     * directório que espelha `prompts/` (ex.: `filesDir/updates/content/prompts`).
     * Null (omissão) = comportamento idêntico ao de sempre, só classpath.
     * Quem muda isto tem de chamar [clearCache] a seguir, senão o que já foi lido fica em cache.
     */
    @Volatile var overlayDir: File? = null

    /** Esquece o que já foi lido; a próxima leitura volta a procurar overlay → classpath. */
    fun clearCache() = cache.clear()

    /** Um prompt do overlay só conta se for ficheiro regular dentro do directório, de tamanho razoável e não vazio. */
    private fun overlayText(path: String): String? {
        val dir = overlayDir ?: return null
        return runCatching {
            val root = dir.canonicalFile
            val file = File(root, path).canonicalFile
            // canonical resolve ".." e links: fora do directório nunca é lido.
            if (!file.path.startsWith(root.path + File.separator)) return null
            if (!file.isFile || file.length() !in 1..MAX_OVERLAY_BYTES) return null
            file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** 资源原文(去掉首尾空白)。Com overlay instalado, o overlay vence o classpath. */
    fun read(path: String): String = cache.getOrPut(path) {
        overlayText(path) ?: run {
            // Recurso em falta nunca derruba o processo (crash Honor 2026-12-17): fallback mínimo.
            val stream = Prompts::class.java.getResourceAsStream("/prompts/$path")
            if (stream == null) {
                System.err.println("MikaPrompts missing prompts/$path, using fallback")
                "Ferramenta disponível. Use com cuidado e confirme antes de acções que alteram estado."
            } else stream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
        }
    }

    /** Maior prompt aceite do overlay; o manifesto de actualização impõe o mesmo limite por ficheiro. */
    private const val MAX_OVERLAY_BYTES = 512L * 1024

    fun system(name: String): String = read("system/$name.md")

    fun capability(name: String): String = read("capabilities/$name.md")

    fun role(name: String): String = read("roles/$name.md")

    /** 入口工具那一组收着时的短说明(prompts/entries/<工具名>.md)。 */
    fun entry(tool: String): String = read("entries/$tool.md")

    /** 一个工具发给模型的说明(prompts/tools/<file>.md),填好占位符。 */
    fun tool(file: String, vararg vars: Pair<String, Any?>): String = fill(read("tools/$file.md"), vars.toMap())

    /** 一遍替换:填进去的值(屏上的字、用户的话)里即使有 {{…}} 也原样保留。 */
    fun fill(template: String, vars: Map<String, Any?>): String = PLACEHOLDER.replace(template) { m ->
        val k = m.groupValues[1]
        vars[k]?.toString() ?: ""
    }

    private val PLACEHOLDER = Regex("\\{\\{([a-z0-9_]+)\\}\\}")
}

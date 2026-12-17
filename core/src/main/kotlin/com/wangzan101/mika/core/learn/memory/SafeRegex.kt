package com.wangzan101.mika.core.learn.memory

import java.util.regex.PatternSyntaxException

/**
 * Compila [pattern]; se o motor de regex do aparelho a rejeitar (o ICU do Android 8
 * não aceita, por exemplo, propriedades de script como `\p{IsHan}` nem intersecções
 * de classes `&&`), usa [fallback] em vez de deixar a excepção matar a inicialização
 * da classe — foi assim que a v69 crashou no Honor ao começar a operar
 * (ExceptionInInitializerError em UserUtterances). Nos motores modernos o padrão
 * principal compila e o comportamento é o de sempre.
 */
internal fun safeRegex(pattern: String, fallback: String): Regex =
    try {
        Regex(pattern)
    } catch (e: PatternSyntaxException) {
        System.err.println("Mika: regex rejeitada pelo motor do aparelho, a usar fallback: ${e.message}")
        Regex(fallback)
    }

/**
 * Intervalos Unicode Han explícitos (Ext. A, bloco principal, compatibilidade),
 * para usar em vez de `\p{IsHan}`, que o ICU do Android 8 rejeita com
 * U_ILLEGAL_ARGUMENT_ERROR. Cobre os caracteres Han do plano BMP usados em nomes
 * de lugares e texto corrente.
 */
internal const val HAN_RANGES = "\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF"

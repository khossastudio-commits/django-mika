# v71 — Crash de regex no Android 8 (ICU) corrigido (2026-12-17)

## Causa (confirmada no Honor, Huawei STF-L09, Android 8.0 API 26, v69)

Ao começar a operar, `RunPrepStages.assembleMemory` tocou em `UserUtterances` e a
inicialização da classe morreu:

```
java.lang.ExceptionInInitializerError
Caused by: java.util.regex.PatternSyntaxException: U_ILLEGAL_ARGUMENT_ERROR
\p{IsHan}{2}(?:小区|大厦|…)
    at UserUtterances.<clinit> (UserUtterances.kt:154)
```

O motor de regex do Android é o ICU, não o do Java de desktop. O ICU do Android 8
**não aceita propriedades de script** `\p{IsHan}` (nem `\p{In…}`, `\p{sc=…}`).
Como o padrão estava num `val` de companion object, a excepção virou
`ExceptionInInitializerError` e matou a operação. Boa notícia: a v69 abriu e o
diagnóstico funcionou — foi ele que nos deu este trace.

## Correcções (5 ficheiros, nenhuma função removida)

1. **`UserUtterances.kt`** — `PLACE` passa a usar intervalos Han explícitos
   `[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]{2}(?:小区|…)` (Ext. A + bloco
   principal + compatibilidade), mesma semântica para nomes de lugares.
2. **`MemoryIndex.kt`** — `WORD` era `[\p{L}\p{M}\p{N}&&[^\p{IsHan}]]+`:
   intersecção de classes `&&` (sintaxe Java, risco no ICU) **e** `\p{IsHan}`.
   Reescrito como `(?:(?![intervalos Han])[\p{L}\p{M}\p{N}])+` — lookahead
   negativo por carácter, semântica idêntica: letras/marcas/números, nunca Han
   (o Han continua tratado pelo ramo próprio do `Tokenize`, e misturas tipo
   «DiDi打车» continuam a partir em «DiDi» + bigramas Han; verificado).
3. **`MemoryRequests.kt`** — segunda intersecção encontrada na auditoria:
   `AR_W0 = "(?<![\p{L}&&[^وف]])"` reescrito como
   `"(?:(?<![\p{L}])|(?<=[وف]))"` (equivalente lógico exacto, verificado:
   وتذكر/فتذكر aceites, اتذكر recusado).
4. **`SafeRegex.kt` (novo)** — `safeRegex(pattern, fallback)`: se o motor do
   aparelho rejeitar um padrão com `PatternSyntaxException`, regista e usa o
   fallback simples em vez de matar a inicialização da classe. Aplicado a todas
   as regex de companion/object no caminho de memória (`UserUtterances`:
   CLAUSE_END, QUOTED, DIGITS, LATIN, PLACE, PERSON; `MemoryIndex`: WORD,
   SPACE). Fallbacks: equivalentes simples ou `(?!)` (desliga só esse detector).
   Nos Android modernos o padrão principal compila e nada muda.
5. **`app/build.gradle.kts`** — versionCode **71**.

## Auditoria regex completa (app/src/main + core/src/main, só .kt)

- Propriedades `\p{…}` encontradas: `\p{L}` (82), `\p{Nd}` (11), `\p{N}` (7),
  `\p{Z}` (4), `\p{Zs}` (3), `\p{Mn}` (2), `\p{M}` (1), `\p{Cf}` (1), `\p{Cc}` (1)
  — categorias Unicode standard, suportadas pelo ICU do Android 8. E `\p{IsHan}`
  (2) — **corrigidas**, eram as únicas de script/bloco.
- Intersecções `&&[...]`: 2 — **ambas corrigidas** (MemoryIndex, MemoryRequests).
- Classes POSIX `[:alpha:]` etc.: nenhuma.
- `(?U)`, `\Q…\E`, grupos atómicos `(?>`, possessivos, `\h/\v/\R/\G`: nenhum
  (o código já tinha comentários a evitar `(?U)` pelo ICU).
- `\X` (grapheme, SpeechSplit.kt): suportado pelo ICU — mantido.
- Lookbehinds: todos de comprimento fixo (1 carácter/classe, poucos de 2–3
  caracteres fixos) — suportados pelo ICU; nenhum de comprimento variável.
- Flags inline `(?i)`: suportadas.
- `Character.UnicodeScript.of` / `UnicodeBlock.of`: APIs Java presentes no
  Android 8 (não são regex); o próprio crash passou por `isHan` sem problema.

## Patch

`DJANGO-MIKA-2-V71.patch` (7.649 bytes, 5 ficheiros) — só estas alterações,
snapshot antes/depois, verificado com `git apply` sobre o snapshot v70 com
resultado idêntico ficheiro a ficheiro. Compilar continuando na tarefa Manus
existente (`jdTD2LXbr0VyJ4TDogxLgO`, que já tem v70) aplicando só este patch,
ou clone + crashfix + diag + v70 + v71.

## Riscos

- Intervalos Han explícitos cobrem o BMP corrente; Han suplementar (Ext. B+,
  U+20000+, pares de substituição) não entra no `PLACE`/`WORD` — limitação que
  já existia na prática (`isHan(Char)` também é BMP) e irrelevante para nomes
  de lugares e tokenização correntes.
- Se algum outro padrão for rejeitado num aparelho exótico, o `safeRegex`
  degrada só esse detector (ex.: PLACE desligado) em vez de crashar — a
  memória continua a funcionar.
- Não compilado aqui; erros de compilação só aparecem no Manus. Semântica dos
  três padrões reescritos verificada por teste equivalente fora do Android.

## Teste no Honor

Instalar v71 por cima (71 > 70, sem desinstalar), abrir e **começar a operar**
(mandar uma mensagem / pedir uma tarefa — foi aí que a v69 crashou). Esperado:
sem crash de `UserUtterances`; se aparecer tela de erro, captura do texto.

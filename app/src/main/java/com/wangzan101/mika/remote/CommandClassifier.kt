package com.wangzan101.mika.remote

/**
 * Classificador conservador de comandos remotos.
 *
 * Regra: só é [ReadOnly] o que está explicitamente na allowlist de leitura e
 * sem truques de shell (pipes, redirecionamentos, substituições, comandos
 * compostos). Tudo o resto exige confirmação prévia do utilizador — incluindo
 * comandos desconhecidos. Na dúvida, confirma-se: um falso "precisa de
 * confirmação" custa um toque; um falso "leitura" pode apagar ficheiros no
 * computador de outra pessoa.
 *
 * Puro e testável (sem Android), para reutilizar na UI, no agente e em testes.
 */
sealed interface CommandClassification {
    data object ReadOnly : CommandClassification

    data class NeedsConfirmation(
        val reason: String,
        /** Destrutivo/irreversível ou elevação de privilégio: a UI deve avisar com mais força. */
        val highRisk: Boolean = false,
    ) : CommandClassification

    data class Invalid(val reason: String) : CommandClassification
}

object CommandClassifier {

    private val READ_ONLY_COMMANDS = setOf(
        "ls", "cat", "pwd", "whoami", "hostname", "id", "uname", "uptime", "df", "du",
        "free", "ps", "head", "wc", "stat", "file", "which", "basename", "dirname",
        "readlink", "realpath", "lsblk", "grep", "egrep", "fgrep", "echo", "printf",
        "cut", "tr", "uniq", "test", "[", "true", "false", "groups", "tty", "arch",
        "nproc", "vmstat", "iostat", "mpstat", "lsusb", "lspci", "lsmod", "dmesg",
    )

    private val HIGH_RISK_COMMANDS = setOf(
        "rm", "dd", "shred", "truncate", "shutdown", "reboot", "poweroff", "halt",
        "kill", "killall", "pkill", "chmod", "chown", "chgrp", "useradd", "userdel",
        "usermod", "passwd", "iptables", "nft", "ufw", "fdisk", "parted", "mkfs",
        "wipefs", "init", "telinit",
    )

    fun classify(rawCommand: String): CommandClassification {
        val command = rawCommand.trim()
        if (command.isEmpty()) return CommandClassification.Invalid("Comando vazio.")
        if (command.length > 4096) return CommandClassification.Invalid("Comando demasiado longo (máx. 4096).")

        shellTrick(command)?.let { return CommandClassification.NeedsConfirmation(it) }

        val tokens = tokenize(command)
            ?: return CommandClassification.NeedsConfirmation("Aspas por fechar; não dá para classificar com segurança.")
        if (tokens.isEmpty()) return CommandClassification.Invalid("Comando vazio.")

        // VAR=valor comando ... pode injectar bibliotecas (LD_PRELOAD) ou mudar comportamento.
        if (tokens.first().contains('=') && !tokens.first().startsWith("-"))
            return CommandClassification.NeedsConfirmation("Atribuição de variável de ambiente antes do comando.")

        val program = tokens.first().substringAfterLast('/')
        val args = tokens.drop(1)

        if (program in setOf("sudo", "doas", "su"))
            return CommandClassification.NeedsConfirmation("Elevação de privilégio ($program).", highRisk = true)
        if (program in HIGH_RISK_COMMANDS || program.startsWith("mkfs"))
            return CommandClassification.NeedsConfirmation("Comando destrutivo ou de administração ($program).", highRisk = true)

        return when (program) {
            in READ_ONLY_COMMANDS -> classifyReadOnlyArgs(program, args)
            "tail" -> if (args.any { it == "-f" || it == "-F" || it.startsWith("--follow") })
                CommandClassification.NeedsConfirmation("tail -f fica a seguir o ficheiro (bloqueia).")
            else CommandClassification.ReadOnly

            "date" -> if (args.isEmpty() || args.all { it.startsWith("+") || it in setOf("-u", "--utc", "-R", "--rfc-email") })
                CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("date com argumentos pode acertar o relógio.")

            "mount" -> if (args.isEmpty()) CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("mount com argumentos altera montagens.")

            "crontab" -> if (args == listOf("-l")) CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("crontab pode alterar tarefas agendadas.")

            "find" -> if (args.any { it in setOf("-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprintf", "-fls") })
                CommandClassification.NeedsConfirmation("find com -exec/-delete executa ou apaga.", highRisk = true)
            else CommandClassification.ReadOnly

            "rg" -> if (args.any { it == "--pre" || it.startsWith("--pre=") || it.startsWith("--pre-glob") })
                CommandClassification.NeedsConfirmation("rg --pre executa um programa por ficheiro.")
            else CommandClassification.ReadOnly

            "sort" -> if (args.any { it == "-o" || it.startsWith("--output") || it.startsWith("-o") && it.length > 2 })
                CommandClassification.NeedsConfirmation("sort -o escreve num ficheiro.")
            else CommandClassification.ReadOnly

            "git" -> classifyGit(args)
            "systemctl" -> classifySystemctl(args)
            "service" -> if (args.size == 2 && args[1] == "status") CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("service pode arrancar/parar serviços.")

            "ip" -> classifyIp(args)
            "ss", "netstat" -> CommandClassification.ReadOnly
            "docker", "podman" -> if (args.firstOrNull() in setOf("ps", "images", "logs", "inspect", "version", "info", "stats") &&
                args.none { it == "-f" || it == "--follow" }
            ) CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("docker/podman pode criar, parar ou apagar contentores.")

            "kubectl" -> if (args.firstOrNull() in setOf("get", "describe", "logs", "version") &&
                args.none { it == "-f" || it == "--follow" || it == "-w" || it == "--watch" }
            ) CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("kubectl pode alterar o cluster.")

            "env", "printenv", "set", "history" ->
                CommandClassification.NeedsConfirmation("$program pode expor segredos do ambiente/histórico.")

            "curl", "wget", "nc", "netcat", "ssh", "scp", "sftp", "rsync", "ftp" ->
                CommandClassification.NeedsConfirmation("$program faz rede/transferência de ficheiros.")

            else -> CommandClassification.NeedsConfirmation("Comando fora da allowlist de leitura: $program.")
        }
    }

    private fun classifyReadOnlyArgs(program: String, args: List<String>): CommandClassification {
        // Mesmo comandos de leitura têm flags que escrevem/executam.
        val dangerous = when (program) {
            "dmesg" -> args.any { it in setOf("-C", "--clear", "-c", "--read-clear") }
            "ps" -> false
            else -> false
        }
        return if (dangerous) CommandClassification.NeedsConfirmation("$program com flag que altera estado.")
        else CommandClassification.ReadOnly
    }

    private fun classifyGit(args: List<String>): CommandClassification {
        var rest = args
        // git -C <dir> <sub> é leitura; git -c chave=valor pode definir pager/sshCommand que executam código.
        while (rest.isNotEmpty()) {
            when {
                rest.first() == "-C" && rest.size >= 2 -> rest = rest.drop(2)
                rest.first() == "-c" || rest.first().startsWith("--config-env") ->
                    return CommandClassification.NeedsConfirmation("git -c pode injectar comandos (pager/ssh).", highRisk = true)
                rest.first().startsWith("-") ->
                    return CommandClassification.NeedsConfirmation("Opção global do git não classificada: ${rest.first()}.")
                else -> break
            }
        }
        val sub = rest.firstOrNull()
            ?: return CommandClassification.NeedsConfirmation("git sem subcomando.")
        val subArgs = rest.drop(1)
        if (subArgs.any { it.startsWith("--output") || it == "--ext-diff" || it == "--textconv" })
            return CommandClassification.NeedsConfirmation("git $sub com flag que escreve ou executa programa externo.")
        return when (sub) {
            "status", "log", "diff", "show", "rev-parse", "describe", "ls-files", "blame", "shortlog" ->
                CommandClassification.ReadOnly

            "branch" -> if (subArgs.all { it in setOf("-a", "-r", "-v", "-vv", "--list", "--all", "--remotes", "--verbose") })
                CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("git branch pode criar/apagar branches.")

            "remote" -> if (subArgs.isEmpty() || subArgs == listOf("-v") || subArgs == listOf("--verbose"))
                CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("git remote pode alterar remotos.")

            "stash" -> if (subArgs.firstOrNull() in setOf("list", "show")) CommandClassification.ReadOnly
            else CommandClassification.NeedsConfirmation("git stash pode alterar a árvore de trabalho.")

            else -> CommandClassification.NeedsConfirmation("git $sub pode alterar o repositório ou fazer rede.")
        }
    }

    private fun classifySystemctl(args: List<String>): CommandClassification {
        val sub = args.firstOrNull { !it.startsWith("-") }
        return if (sub in setOf("status", "is-active", "is-enabled", "is-failed", "list-units", "list-timers", "show", "cat"))
            CommandClassification.ReadOnly
        else CommandClassification.NeedsConfirmation("systemctl $sub pode arrancar/parar/alterar serviços.", highRisk = sub in setOf("poweroff", "reboot", "halt"))
    }

    private fun classifyIp(args: List<String>): CommandClassification {
        val first = args.firstOrNull() ?: return CommandClassification.ReadOnly
        val second = args.getOrNull(1)
        val readObjects = setOf("addr", "address", "link", "route", "neigh", "neighbour", "rule")
        return if (first in readObjects && (second == null || second in setOf("show", "list", "get")))
            CommandClassification.ReadOnly
        else CommandClassification.NeedsConfirmation("ip pode alterar a configuração de rede.")
    }

    /**
     * Truques de shell fora de aspas: compostos, pipes, redirecionamentos e
     * substituições tornam qualquer allowlist inútil — confirmação sempre.
     * (v1 conservadora: nem `ls | head` passa sem confirmar.)
     */
    private fun shellTrick(command: String): String? {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                c == '\\' && !inSingle -> i++ // salta o carácter escapado
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                !inSingle && !inDouble -> when (c) {
                    ';', '\n', '\r' -> return "Comandos compostos (;) precisam de confirmação."
                    '|' -> return "Pipes (|) precisam de confirmação."
                    '&' -> return "Operadores & / && / segundo plano precisam de confirmação."
                    '>', '<' -> return "Redirecionamento ($c) escreve/lê ficheiros: precisa de confirmação."
                    '`' -> return "Substituição de comando (`...`) precisa de confirmação."
                    '$' -> if (command.getOrNull(i + 1) == '(')
                        return "Substituição de comando \$(...) precisa de confirmação."
                }
                // Dentro de aspas duplas, $(...) e `...` ainda executam.
                inDouble && c == '`' -> return "Substituição de comando (`...`) precisa de confirmação."
                inDouble && c == '$' && command.getOrNull(i + 1) == '(' ->
                    return "Substituição de comando \$(...) precisa de confirmação."
            }
            i++
        }
        return null
    }

    /** Tokeniza respeitando aspas simples/duplas e escapes. Null = aspas por fechar. */
    internal fun tokenize(command: String): List<String>? {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false
        var hasToken = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                c == '\\' && !inSingle && i + 1 < command.length -> {
                    current.append(command[i + 1]); hasToken = true; i++
                }
                c == '\'' && !inDouble -> { inSingle = !inSingle; hasToken = true }
                c == '"' && !inSingle -> { inDouble = !inDouble; hasToken = true }
                c.isWhitespace() && !inSingle && !inDouble -> {
                    if (hasToken) { tokens += current.toString(); current.clear(); hasToken = false }
                }
                else -> { current.append(c); hasToken = true }
            }
            i++
        }
        if (inSingle || inDouble) return null
        if (hasToken) tokens += current.toString()
        return tokens
    }
}

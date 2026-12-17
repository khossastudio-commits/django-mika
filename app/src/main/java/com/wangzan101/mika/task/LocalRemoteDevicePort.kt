package com.wangzan101.mika.task

import android.content.Context
import com.wangzan101.mika.core.remote.RemoteConfirm
import com.wangzan101.mika.core.remote.RemoteConfirmRequest
import com.wangzan101.mika.core.remote.RemoteDeviceInfo
import com.wangzan101.mika.core.remote.RemoteDevicePort
import com.wangzan101.mika.core.remote.RemoteExecInfo
import com.wangzan101.mika.core.remote.RemoteProbeInfo
import com.wangzan101.mika.remote.JschRemoteShell
import com.wangzan101.mika.remote.RemoteAuditLog
import com.wangzan101.mika.remote.RemoteConfirmer
import com.wangzan101.mika.remote.RemoteDeviceService
import com.wangzan101.mika.remote.RemoteDeviceStore
import com.wangzan101.mika.remote.RemoteExecOutcome

/**
 * Adaptador da ferramenta `remote_device` para o módulo SSH do app.
 * A confirmação vem do AskPort da tarefa (utilizador presente); sem ela,
 * comandos que alteram estado e host keys novas são recusados pelo serviço.
 * Segredos nunca atravessam esta fronteira.
 */
class LocalRemoteDevicePort(context: Context) : RemoteDevicePort {

    private val appContext = context.applicationContext
    private val store by lazy { RemoteDeviceStore.create(appContext) }
    private val audit by lazy { RemoteAuditLog.create(appContext) }

    private fun service(): RemoteDeviceService = RemoteDeviceService(
        store = store,
        shell = JschRemoteShell(),
        audit = audit,
    )

    override fun list(): List<RemoteDeviceInfo> = service().list().map { device ->
        RemoteDeviceInfo(
            id = device.id,
            name = device.name,
            host = device.host,
            port = device.port,
            username = device.username,
            auth = device.authMethod.name.lowercase(),
            addressKind = device.addressKind.name.lowercase(),
            warning = device.publicAddressWarning,
            hostKeyPinned = device.hostKeyFingerprint != null,
            hostKeyFingerprint = device.hostKeyFingerprint,
            lastStatus = device.lastStatus.name.lowercase(),
            lastConnectedAtMs = device.lastConnectedAtMs,
        )
    }

    override suspend fun test(idOrName: String): RemoteProbeInfo {
        val probe = service().testConnection(idOrName)
        val warning = store.device(idOrName)?.publicAddressWarning
        return RemoteProbeInfo(
            reachable = probe.reachable,
            sshBanner = probe.sshBanner,
            latencyMs = probe.latencyMs,
            error = probe.error,
            warning = warning,
        )
    }

    override suspend fun exec(
        idOrName: String,
        command: String,
        timeoutMs: Long,
        confirm: RemoteConfirm?,
    ): RemoteExecInfo {
        val outcome = service().execute(
            idOrName = idOrName,
            command = command,
            timeoutMs = timeoutMs,
            confirmerOverride = confirm?.let { confirmer ->
                RemoteConfirmer { request ->
                    confirmer.confirmCommand(
                        RemoteConfirmRequest(
                            deviceName = request.device.name,
                            host = request.device.host,
                            username = request.device.username,
                            command = request.command,
                            reason = request.reason,
                            highRisk = request.highRisk,
                        ),
                    )
                }
            },
            confirmFirstHostKeyOverride = confirm?.let { confirmer ->
                { device, fingerprint ->
                    confirmer.confirmHostKey(device.name, device.host, fingerprint)
                }
            },
        )
        return when (outcome) {
            is RemoteExecOutcome.Completed -> RemoteExecInfo.Completed(
                exitCode = outcome.result.exitCode,
                stdout = outcome.result.stdout,
                stderr = outcome.result.stderr,
                timedOut = outcome.result.timedOut,
                outputTruncated = outcome.result.outputTruncated,
                durationMs = outcome.result.durationMs,
                hostKeyPinnedNow = outcome.hostKeyPinnedNow,
                warning = outcome.warning,
            )
            is RemoteExecOutcome.ConfirmationRequired -> RemoteExecInfo.ConfirmationRequired(
                outcome.request.toInfo(),
            )
            is RemoteExecOutcome.ConfirmationDenied -> RemoteExecInfo.ConfirmationDenied(
                outcome.request.toInfo(),
            )
            is RemoteExecOutcome.Invalid -> RemoteExecInfo.Invalid(outcome.reason)
            is RemoteExecOutcome.Failed -> RemoteExecInfo.Failed(outcome.error, outcome.kind)
        }
    }

    private fun com.wangzan101.mika.remote.RemoteConfirmationRequest.toInfo() =
        RemoteConfirmRequest(
            deviceName = device.name,
            host = device.host,
            username = device.username,
            command = command,
            reason = reason,
            highRisk = highRisk,
        )
}

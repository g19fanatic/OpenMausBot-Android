package com.openmausbot.companion.connector

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.openmausbot.companion.BuildConfig
import com.openmausbot.companion.core.DeviceToolResult
import com.openmausbot.companion.core.Frame
import com.openmausbot.companion.core.PhoneJob
import com.openmausbot.companion.core.PhoneJobErrorCode
import com.openmausbot.companion.core.PhoneJobResult
import com.openmausbot.companion.permissions.CompanionPermissions
import com.openmausbot.companion.storage.ConnectorToolKind
import com.openmausbot.companion.storage.DeviceConnectorPreferences
import kotlinx.serialization.json.JsonObject

interface DeviceToolExecutor {
    suspend fun calendarList(args: JsonObject): JsonObject
    suspend fun phoneListEvents(args: JsonObject): JsonObject
    suspend fun contactsSearch(args: JsonObject): JsonObject
    suspend fun phoneSearchContacts(args: JsonObject): JsonObject
    suspend fun notificationsRecent(args: JsonObject): JsonObject
    suspend fun phoneDial(args: JsonObject): JsonObject
    suspend fun phoneListMessageThreads(args: JsonObject): JsonObject
    suspend fun phoneListMessages(args: JsonObject): JsonObject
    suspend fun phoneSearchMessages(args: JsonObject): JsonObject
    suspend fun phoneSendMessage(args: JsonObject): JsonObject
    suspend fun phoneSendSms(args: JsonObject): JsonObject
}

/**
 * Dispatches [Frame.DeviceToolRequest] frames and `/api/phones/self/jobs`
 * [PhoneJob] items to the corresponding Android tool provider after verifying
 * tool name, flavor capability, opt-in toggle state, and foreground BAL constraints.
 * Never logs arguments or personal data.
 */
class DeviceToolDispatcher(
    private val isToolEnabled: (ConnectorToolKind) -> Boolean,
    private val isAppInForeground: () -> Boolean,
    private val executor: DeviceToolExecutor,
    private val smsDirectSupported: Boolean = BuildConfig.SMS_DIRECT_SUPPORTED,
) {
    constructor(
        context: Context,
        preferences: DeviceConnectorPreferences,
        permissions: CompanionPermissions,
        smsSentLog: SmsSentLog = SmsSentLog(context.applicationContext),
        onDirectSmsSent: (recipientLabel: String, snippet: String) -> Unit = { _, _ -> },
        smsDirectSupported: Boolean = BuildConfig.SMS_DIRECT_SUPPORTED,
    ) : this(
        isToolEnabled = preferences::isEnabled,
        isAppInForeground = {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        },
        executor = AndroidDeviceTools(
            context = context.applicationContext,
            permissions = permissions,
            canResolveContacts = {
                preferences.isEnabled(ConnectorToolKind.CONTACTS) && permissions.contactsGranted()
            },
            smsSentLog = smsSentLog,
            onDirectSmsSent = onDirectSmsSent,
        ),
        smsDirectSupported = smsDirectSupported,
    )

    suspend fun dispatch(request: Frame.DeviceToolRequest): DeviceToolResult {
        val outcome = executeTool(request.tool, request.args)
        return if (outcome.ok) {
            DeviceToolResult(
                requestId = request.requestId,
                ok = true,
                result = outcome.result,
            )
        } else {
            DeviceToolResult(
                requestId = request.requestId,
                ok = false,
                error = outcome.error,
            )
        }
    }

    suspend fun dispatchPhoneJob(job: PhoneJob): PhoneJobResult =
        executeTool(job.tool, job.arguments)

    private suspend fun executeTool(tool: String, args: JsonObject): PhoneJobResult {
        val kind = ConnectorToolKind.fromToolName(tool)
            ?: return PhoneJobResult.failure(
                error = "Unknown tool: $tool",
                code = PhoneJobErrorCode.UNSUPPORTED,
            )

        if ((kind == ConnectorToolKind.SMS_READ || kind == ConnectorToolKind.SMS_SEND) && !smsDirectSupported) {
            return PhoneJobResult.failure(
                error = "Direct SMS tools are not supported in this Play build",
                code = PhoneJobErrorCode.UNSUPPORTED,
            )
        }

        if (!isToolEnabled(kind)) {
            return PhoneJobResult.failure(
                error = "Tool '$tool' is disabled in Android settings",
                code = PhoneJobErrorCode.DENIED,
            )
        }

        if ((kind == ConnectorToolKind.PHONE_DIAL || kind == ConnectorToolKind.SMS_DRAFT) && !isAppInForeground()) {
            val errorMessage = if (kind == ConnectorToolKind.SMS_DRAFT) {
                "Cannot open SMS composer while app is in background"
            } else {
                "Cannot open dialer while app is in background"
            }
            return PhoneJobResult.failure(
                error = errorMessage,
                code = PhoneJobErrorCode.FOREGROUND_REQUIRED,
            )
        }

        return try {
            val result = when (tool) {
                "PHONE_LIST_EVENTS" -> executor.phoneListEvents(args)
                "PHONE_SEARCH_CONTACTS" -> executor.phoneSearchContacts(args)
                "PHONE_LIST_MESSAGE_THREADS", "android_sms_threads" -> executor.phoneListMessageThreads(args)
                "PHONE_LIST_MESSAGES", "android_sms_list" -> executor.phoneListMessages(args)
                "PHONE_SEARCH_MESSAGES", "android_sms_search" -> executor.phoneSearchMessages(args)
                "PHONE_SEND_MESSAGE", "android_sms_draft" -> executor.phoneSendMessage(args)
                "PHONE_SEND_SMS", "android_sms_send" -> executor.phoneSendSms(args)
                else -> when (kind) {
                    ConnectorToolKind.CALENDAR -> executor.calendarList(args)
                    ConnectorToolKind.CONTACTS -> executor.contactsSearch(args)
                    ConnectorToolKind.NOTIFICATIONS -> executor.notificationsRecent(args)
                    ConnectorToolKind.PHONE_DIAL -> executor.phoneDial(args)
                    ConnectorToolKind.SMS_READ -> executor.phoneListMessages(args)
                    ConnectorToolKind.SMS_DRAFT -> executor.phoneSendMessage(args)
                    ConnectorToolKind.SMS_SEND -> executor.phoneSendSms(args)
                }
            }
            PhoneJobResult.success(result)
        } catch (_: SecurityException) {
            PhoneJobResult.failure(
                error = "Permission denied for $tool",
                code = PhoneJobErrorCode.DENIED,
            )
        } catch (_: ActivityNotFoundException) {
            val message = if (kind == ConnectorToolKind.SMS_DRAFT) {
                "No SMS app installed on this device"
            } else {
                "No app installed to handle $tool"
            }
            PhoneJobResult.failure(
                error = message,
                code = PhoneJobErrorCode.UNSUPPORTED,
            )
        } catch (e: IllegalArgumentException) {
            PhoneJobResult.failure(
                error = e.message ?: "Invalid arguments for $tool",
            )
        } catch (_: Throwable) {
            PhoneJobResult.failure(
                error = "Tool '$tool' failed",
            )
        }
    }
}

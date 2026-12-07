package com.halo.skylark.sdk

import org.json.JSONObject

/** SHARED still requires the user's context grant. TASK_ONLY requires hub support. */
enum class HubContextMode(val wire: String) { SHARED("shared"), TASK_ONLY("task_only") }

/** Whether an AI request may already have reached the upstream service. Never auto-replay UNKNOWN. */
enum class HubSubmission { NOT_SUBMITTED, UNKNOWN, REJECTED }

class HubException(
    message: String,
    val code: String = "HUB_ERROR",
    val retryable: Boolean = false,
    val submission: HubSubmission = HubSubmission.UNKNOWN,
    val diagnostic: JSONObject = JSONObject(),
    cause: Throwable? = null,
) : Exception(message, cause)

/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.data.repository

/**
 * The result of a data-related operation.
 */
sealed class DataResult<out T> {
    // The operation succeeded, the resulting object is in [data].
    data class Success<T>(val data: T) : DataResult<T>()

    // The operation could not be completed because the subject was not found.
    data class NotFound(val id: String) : DataResult<Nothing>()

    // The operation could be be completed, details in the message.
    data class Error(
        val message: String,
        val code: DataErrorCode? = null,
    ) : DataResult<Nothing>()
}

/** Stable, backend-neutral reasons that a data operation was rejected. */
enum class DataErrorCode(val activityMessage: String) {
    ACTIVITY_FULL("This activity is full."),
    ACTIVITY_START_LIMIT_REACHED("Activity start limit reached."),
    ACTIVITY_ALREADY_ACTIVE("You're already in an activity -- leave it first"),
    EVENT_PASS_CONFIRMATION_REQUIRED("Confirm Event Pass redemption before starting this activity."),
    ACTIVITY_ENTITLEMENT_LAPSED("Continuous Premium or Pro coverage has lapsed."),
    ACTIVITY_NOT_READY("Mark the scheduled activity ready before starting it."),
    ACTIVITY_SCHEDULED_START_NOT_REACHED("The scheduled activity cannot start before its reserved time."),
    ACTIVITY_START_UNAVAILABLE("Couldn't start the activity. Try again."),
}

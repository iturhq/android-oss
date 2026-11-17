/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.domain.id

import java.net.URI

private const val ACTIVITY_LINK_HOST = "itur.cat"
private val RESERVED_TENANTS = setOf("a", "t", "admin", "api", "www")

@JvmInline
value class IturTenantId(val value: String) {
    init {
        require(isValid(value)) { "Invalid tenant identifier: $value" }
    }

    companion object {
        val DEFAULT = IturTenantId("itur")

        fun from(value: String): IturTenantId? = value.takeIf(::isValid)?.let(::IturTenantId)

        private fun isValid(value: String) = value.matches(Regex("[a-z][a-z0-9-]{1,31}")) && value !in RESERVED_TENANTS
    }
}

sealed interface IturActivityLink {
    data class DefaultTenant(val activityId: IturActivityId) : IturActivityLink

    data class OtherTenant(val tenant: IturTenantId, val activityId: IturActivityId) : IturActivityLink

    data object NotActivityLink : IturActivityLink

    companion object {
        fun from(url: String): IturActivityLink {
            val uri = runCatching { URI(url) }.getOrNull() ?: return NotActivityLink
            if (uri.scheme?.lowercase() !in setOf("http", "https") ||
                !uri.host.equals(ACTIVITY_LINK_HOST, ignoreCase = true) ||
                uri.port != -1 ||
                uri.userInfo != null
            ) {
                return NotActivityLink
            }

            val parts = uri.rawPath?.split('/') ?: return NotActivityLink
            if (parts.size != 5 || parts[0].isNotEmpty() || parts[1] != "t" || parts[3] != "a") {
                return NotActivityLink
            }
            val tenant = IturTenantId.from(parts[2]) ?: return NotActivityLink
            val activityId = runCatching { IturActivityId(parts[4]) }.getOrNull() ?: return NotActivityLink
            return if (tenant == IturTenantId.DEFAULT) DefaultTenant(activityId) else OtherTenant(tenant, activityId)
        }
    }
}

// WARNING: Value class is not well supported by Firestore.
@JvmInline
value class IturActivityId(override val value: String) : DomainId {
    init {
        require(value.length == 20 && value.all { it.isLetterOrDigit() }) {
            "Invalid activity identifier: $value"
        }
    }

    override fun toString() = value

    companion object {
        /**
         * Extract the activity identifier from an activity URL.
         */
        fun from(url: String): IturActivityId? = (IturActivityLink.from(url) as? IturActivityLink.DefaultTenant)?.activityId
    }
}

/**
 * Provide a URL for this activity identifier.
 */
val IturActivityId.url: String
    get() = "https://itur.cat/t/${IturTenantId.DEFAULT.value}/a/${this.value}"

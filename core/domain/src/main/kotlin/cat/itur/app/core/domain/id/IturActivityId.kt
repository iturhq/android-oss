/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.domain.id

import java.net.URI

private const val ACTIVITY_LINK_HOST = "itur.cat"
private const val ACTIVITY_LINK_PATH_SEGMENTS = 5
private const val ROOT_PATH_INDEX = 0
private const val TENANT_MARKER_INDEX = 1
private const val TENANT_PATH_INDEX = 2
private const val ACTIVITY_MARKER_INDEX = 3
private const val ACTIVITY_PATH_INDEX = 4
private val RESERVED_TENANTS = setOf("a", "t", "admin", "api", "www")

@JvmInline
value class IturTenantId(val value: String) {
    init {
        require(isValid(value)) { "Invalid tenant identifier: $value" }
    }

    companion object {
        val DEFAULT = IturTenantId("itur")

        fun from(value: String): IturTenantId? = value.takeIf(::isValid)?.let(::IturTenantId)

        private fun isValid(value: String): Boolean {
            val matchesPattern = value.matches(Regex("[a-z][a-z0-9-]{1,31}"))
            return matchesPattern && value !in RESERVED_TENANTS
        }
    }
}

sealed interface IturActivityLink {
    data class DefaultTenant(val activityId: IturActivityId) : IturActivityLink

    data class OtherTenant(val tenant: IturTenantId, val activityId: IturActivityId) : IturActivityLink

    data object NotActivityLink : IturActivityLink

    companion object {
        fun from(url: String): IturActivityLink = runCatching { URI(url) }.getOrNull()
            ?.takeIf(::isSupportedUri)
            ?.let(::parsePath)
            ?: NotActivityLink

        private fun parsePath(uri: URI): IturActivityLink? {
            val parts = uri.rawPath?.split('/')?.takeIf(::isActivityPath) ?: return null
            val tenant = IturTenantId.from(parts[TENANT_PATH_INDEX])
            val activityId = runCatching { IturActivityId(parts[ACTIVITY_PATH_INDEX]) }.getOrNull()
            return if (tenant == null || activityId == null) {
                null
            } else if (tenant == IturTenantId.DEFAULT) {
                DefaultTenant(activityId)
            } else {
                OtherTenant(tenant, activityId)
            }
        }

        private fun isActivityPath(parts: List<String>): Boolean = parts.size == ACTIVITY_LINK_PATH_SEGMENTS &&
            parts[ROOT_PATH_INDEX].isEmpty() &&
            parts[TENANT_MARKER_INDEX] == "t" &&
            parts[ACTIVITY_MARKER_INDEX] == "a"

        private fun isSupportedUri(uri: URI): Boolean {
            val supportedScheme = uri.scheme?.lowercase() in setOf("http", "https")
            val supportedHost = uri.host?.equals(ACTIVITY_LINK_HOST, ignoreCase = true) == true
            return supportedScheme && supportedHost && uri.port == -1 && uri.userInfo == null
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

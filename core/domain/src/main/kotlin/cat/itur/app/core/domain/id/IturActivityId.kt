/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.core.domain.id

import java.net.URI

private const val ACTIVITY_LINK_HOST = "itur.cat"
private const val ACTIVITY_LINK_PART_COUNT = 5
private const val ACTIVITY_LINK_TENANT_MARKER = "t"
private const val ACTIVITY_LINK_ACTIVITY_MARKER = "a"
private const val TENANT_PART_INDEX = 2
private const val ACTIVITY_MARKER_PART_INDEX = 3
private const val ACTIVITY_ID_PART_INDEX = 4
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
        fun from(url: String): IturActivityLink = runCatching { URI(url) }
            .getOrNull()
            ?.toIturActivityLink()
            ?: NotActivityLink
    }
}

private fun URI.toIturActivityLink(): IturActivityLink? = takeIf(URI::isSupportedActivityLink)
    ?.rawPath
    ?.split('/')
    ?.takeIf(::isActivityLinkPath)
    ?.toIturActivityLink()

private fun URI.isSupportedActivityLink(): Boolean = listOf(
    scheme?.lowercase() in setOf("http", "https"),
    host.equals(ACTIVITY_LINK_HOST, ignoreCase = true),
    port == -1,
    userInfo == null,
).all { it }

private fun isActivityLinkPath(parts: List<String>): Boolean = listOf(
    parts.size == ACTIVITY_LINK_PART_COUNT,
    parts.firstOrNull().isNullOrEmpty(),
    parts.getOrNull(1) == ACTIVITY_LINK_TENANT_MARKER,
    parts.getOrNull(ACTIVITY_MARKER_PART_INDEX) == ACTIVITY_LINK_ACTIVITY_MARKER,
).all { it }

private fun List<String>.toIturActivityLink(): IturActivityLink? = parseActivityLink(this)

private fun parseActivityLink(parts: List<String>): IturActivityLink? {
    val tenant = IturTenantId.from(parts[TENANT_PART_INDEX])
    return linkFrom(tenant, parts[ACTIVITY_ID_PART_INDEX])
}

private fun linkFrom(tenant: IturTenantId?, activityId: String): IturActivityLink? = tenant?.let {
    runCatching { IturActivityId(activityId) }.getOrNull()?.let { parsedActivityId ->
        link(it, parsedActivityId)
    }
}

private fun link(tenant: IturTenantId, id: IturActivityId): IturActivityLink = if (tenant == IturTenantId.DEFAULT) {
    IturActivityLink.DefaultTenant(id)
} else {
    IturActivityLink.OtherTenant(tenant, id)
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

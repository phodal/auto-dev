package cc.unitmesh.autodev.platform

internal val ADMIN_ROLES = setOf("owner", "admin")
internal val OPERATE_ROLES = ADMIN_ROLES + setOf("operator", "member")
internal val READ_ROLES = OPERATE_ROLES + setOf("viewer")
internal val KEY_ROLES = setOf("admin", "operator", "viewer")

/**
 * Legacy keys omit role and project_ids.
 * Org keys default to admin over every project. User keys inherit membership:
 * owner/admin stay admin, member becomes operator. Missing project_ids means the whole org.
 */
internal fun defaultRoleForLegacyKey(kind: String, membershipRole: String?): String = when {
    kind == "org" -> "admin"
    membershipRole in ADMIN_ROLES -> "admin"
    membershipRole == "viewer" -> "viewer"
    membershipRole == "operator" -> "operator"
    else -> "operator"
}

internal fun normalizeKeyRole(role: String?): String? {
    if (role.isNullOrBlank()) return null
    val normalized = when (role.lowercase()) {
        "owner", "admin" -> "admin"
        "member", "operator" -> "operator"
        "viewer" -> "viewer"
        else -> throw PlatformException(400, "role must be admin, operator, or viewer")
    }
    return normalized
}

internal fun Principal.canRead(): Boolean = role in READ_ROLES
internal fun Principal.canOperate(): Boolean = role in OPERATE_ROLES
internal fun Principal.canAdmin(): Boolean = role in ADMIN_ROLES

internal fun Principal.allowsProject(projectId: String): Boolean =
    projectIds == null || projectId in projectIds

internal fun roleRank(role: String): Int = when (role) {
    "viewer" -> 1
    "operator", "member" -> 2
    "admin", "owner" -> 3
    else -> 0
}

internal fun lowerRole(left: String, right: String): String {
    val normalizedLeft = normalizeKeyRole(left) ?: left
    val normalizedRight = normalizeKeyRole(right) ?: right
    return if (roleRank(normalizedLeft) <= roleRank(normalizedRight)) normalizedLeft else normalizedRight
}

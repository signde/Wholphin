package com.github.damontecres.wholphin.util

import kotlinx.serialization.Serializable

/**
 * Represents a version in the format of `<major>.<minor>.<patch>-<numCommits>-g<gitSha>` as output by `git describe`, with an optional FEL tag suffix (e.g. `-fel` or `-fel.2`)
 */
@Serializable
data class Version(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val numCommits: Int? = null,
    val hash: String? = null,
    val felRevision: Int? = null,
) {
    /**
     * Is this version at least the given version
     */
    fun isAtLeast(version: Version): Boolean {
        if (this.major > version.major) {
            return true
        } else if (this.major == version.major) {
            if (this.minor > version.minor) {
                return true
            } else if (this.minor == version.minor) {
                if (this.patch > version.patch) {
                    return true
                } else if (this.patch == version.patch) {
                    if (this.compareRevisionAndCommits(version) >= 0) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Is this greater than the given version (and not equal to!)
     */
    fun isGreaterThan(version: Version): Boolean {
        if (this.major > version.major) {
            return true
        } else if (this.major == version.major) {
            if (this.minor > version.minor) {
                return true
            } else if (this.minor == version.minor) {
                if (this.patch > version.patch) {
                    return true
                } else if (this.patch == version.patch) {
                    if (this.compareRevisionAndCommits(version) > 0) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Is this less than the given version (and not equal to!)
     */
    fun isLessThan(version: Version): Boolean = this != version && isEqualOrBefore(version)

    /**
     * Is this equal to or before the specified version
     */
    fun isEqualOrBefore(version: Version): Boolean = !isGreaterThan(version)

    private fun compareRevisionAndCommits(version: Version): Int =
        compareValuesBy(this, version, { it.felRevision ?: 0 }, { it.numCommits ?: 0 })

    val releaseTag: String
        get() {
            val base = "v$major.$minor.$patch"
            return when (felRevision) {
                null -> base
                0 -> "$base-fel"
                else -> "$base-fel.$felRevision"
            }
        }

    override fun toString(): String =
        if (numCommits != null && numCommits > 0 && hash != null) {
            "$releaseTag-$numCommits-g$hash"
        } else {
            releaseTag
        }

    companion object {
        private val VERSION_REGEX = Regex("v?(\\d+)\\.(\\d+)\\.(\\d+)(-fel(?:\\.([1-9]\\d*))?)?(?:-(\\d+)-g([a-zA-Z0-9]+))?")

        /**
         * Parse a version string throwing if it is invalid
         */
        fun fromString(version: String): Version {
            val v = tryFromString(version)
            if (v == null) {
                throw IllegalArgumentException(version)
            } else {
                return v
            }
        }

        /**
         * Attempt to parse a version string or else return null
         */
        fun tryFromString(
            version: String?,
            // Upstream migrations compare only the base version and commit count.
            includeFelRevision: Boolean = false,
        ): Version? {
            if (version == null) {
                return null
            }
            val m = VERSION_REGEX.matchEntire(version)
            return if (m == null) {
                null
            } else {
                val major = m.groupValues[1].toIntOrNull() ?: return null
                val minor = m.groupValues[2].toIntOrNull() ?: return null
                val patch = m.groupValues[3].toIntOrNull() ?: return null
                val revision =
                    if (includeFelRevision && m.groups[4] != null) {
                        m.groups[5]?.let { it.value.toIntOrNull() ?: return null } ?: 0
                    } else {
                        null
                    }
                val commits = m.groups[6]?.let { it.value.toIntOrNull() ?: return null }
                Version(major, minor, patch, commits, m.groups[7]?.value, revision)
            }
        }
    }
}

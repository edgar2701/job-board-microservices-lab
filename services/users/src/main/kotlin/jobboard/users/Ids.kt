package jobboard.users

/** Canonical UUID text only: 8-4-4-4-12 hex digits, lowercase or uppercase, no braces, dashes required. */
internal val UUID_SHAPE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/** The token subject must be the canonical lowercase form, as Auth issues it and as the other services require. */
internal val CANONICAL_SUB = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

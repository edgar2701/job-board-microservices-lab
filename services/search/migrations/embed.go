// Package migrations embeds the SQL migration files applied by internal/db.Migrate.
package migrations

import "embed"

// FS holds every V<n>__<name>.sql file in this directory.
//
//go:embed *.sql
var FS embed.FS

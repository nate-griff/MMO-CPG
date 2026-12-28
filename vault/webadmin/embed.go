// Package webadmin embeds the admin SPA's own build output -- a genuinely
// separate go:embed tree from vault/web's, deliberately NOT nested inside
// vault/web/. Nesting it there (e.g. as vault/web/admin/) would make
// vault/web/embed.go's own "//go:embed all:*" pattern recursively pull the
// entire admin bundle into web.FS too (a directory matched by an embed
// pattern is embedded whole, subtree and all), which would let the
// player-facing router's static handler serve admin HTML/JS straight off
// disk at a predictable path -- exactly the "admin surface reachable from
// the player origin" outcome this whole redesign exists to eliminate. A
// sibling top-level package avoids that trap while still giving
// NewAdminRouter its own, separate embedded filesystem, matching the design
// doc's "second, separate embedded filesystem for a second, separate build
// output" (docs/superpowers/specs/2026-08-18-admin-subdomain-design.md).
package webadmin

import "embed"

//go:embed all:*
var FS embed.FS

package api

import "net/http"

// AdminPortHandler serves the configured ADMIN_PORT to the SPA at runtime.
// ADMIN_PORT is operator-configurable (env var, default 8081) and the SPA
// is a static build embedded into the vault binary, so it has no way to
// know the configured admin port at build time -- it has to ask. The
// frontend uses this to compute the admin listener's base URL as
// `${protocol}//${hostname}:${port}`.
type AdminPortHandler struct {
	AdminPort string
}

func (h *AdminPortHandler) Get(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]string{"port": h.AdminPort})
}

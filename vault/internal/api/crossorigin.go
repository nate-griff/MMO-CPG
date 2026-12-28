package api

import (
	"log"
	"net/http"
	"net/url"

	"github.com/nate-griff/MMO-CPG/vault/internal/auth"
)

// sameOriginWrites refuses a state-changing request that a browser says came
// from another site, including a sibling subdomain, which SameSite=Lax cookies
// do not cover. Requests with neither a Sec-Fetch-Site nor an Origin header,
// which is what game adapters send, pass through unchanged, and so do reads.
//
// handlers supplies the address players or admins actually use: its OAuth
// redirect URL is built from BASE_URL or ADMIN_BASE_URL. Trusting that origin
// explicitly keeps the site working behind a proxy that rewrites the Host
// header.
func sameOriginWrites(handlers *auth.Handlers) func(http.Handler) http.Handler {
	protection := http.NewCrossOriginProtection()
	if origin := ownOrigin(handlers); origin != "" {
		if err := protection.AddTrustedOrigin(origin); err != nil {
			log.Printf("cross-origin check: ignoring own origin %q: %v", origin, err)
		}
	}
	return protection.Handler
}

// ownOrigin is the scheme and host of the site handlers signs people in to, or
// "" if it is not known.
func ownOrigin(handlers *auth.Handlers) string {
	if handlers == nil || handlers.OAuthConfig == nil {
		return ""
	}
	u, err := url.Parse(handlers.OAuthConfig.RedirectURL)
	if err != nil || u.Scheme == "" || u.Host == "" {
		return ""
	}
	return u.Scheme + "://" + u.Host
}

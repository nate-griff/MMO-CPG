package api

import (
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"time"

	"golang.org/x/time/rate"
)

// ipRateLimiter is a simple per-client-IP token bucket, following the
// well-known net/http pattern (a mutex-protected map of golang.org/x/time/rate
// limiters, one per IP, swept periodically so it doesn't grow forever). This
// is enough for Phase 1's localhost-only deployment posture: the limiter
// only needs to survive for the lifetime of one vault process and does not
// need to be shared across multiple instances, so an in-memory map is the
// right scope rather than a distributed limiter (Redis, etc.) -- see
// adapterlink.go's Start handler for what this protects and router.go for
// where it's wired in.
type ipRateLimiter struct {
	mu       sync.Mutex
	visitors map[string]*rateVisitor
	r        rate.Limit
	b        int
	// ipHeader is the header a trusted proxy puts the client's address in,
	// or "" to use the connection's own address. See clientIP.
	ipHeader string
}

type rateVisitor struct {
	limiter  *rate.Limiter
	lastSeen time.Time
}

// newIPRateLimiter builds a limiter allowing r events per second, sustained,
// per client IP, with bursts up to b. It also starts a background goroutine
// that prunes IPs not seen in a while, so the visitors map doesn't grow
// forever over the process's lifetime -- see cleanupVisitors.
func newIPRateLimiter(r rate.Limit, b int, ipHeader string) *ipRateLimiter {
	rl := &ipRateLimiter{
		visitors: make(map[string]*rateVisitor),
		r:        r,
		b:        b,
		ipHeader: ipHeader,
	}
	go rl.cleanupVisitors()
	return rl
}

// getLimiter returns the bucket for one caller. middleware keys it on the
// client's IP; ServerLinkHandler calls it directly with a key of its own.
func (rl *ipRateLimiter) getLimiter(ip string) *rate.Limiter {
	rl.mu.Lock()
	defer rl.mu.Unlock()

	v, ok := rl.visitors[ip]
	if !ok {
		limiter := rate.NewLimiter(rl.r, rl.b)
		rl.visitors[ip] = &rateVisitor{limiter: limiter, lastSeen: time.Now()}
		return limiter
	}
	v.lastSeen = time.Now()
	return v.limiter
}

// cleanupVisitors evicts any IP not seen in the last 10 minutes, once a
// minute, for the lifetime of the process. Without this, a long-running
// vault would accumulate one map entry per distinct client IP it has ever
// seen and never release any of them -- a slow, unbounded memory leak. There
// is no ctx here to key this off (ipRateLimiter is constructed once inside
// NewRouter and lives exactly as long as the process does, same as the
// process-lifetime *http.Server values in cmd/vault/main.go), so this loop
// runs forever rather than being cancellable -- that's fine for a goroutine
// that does nothing but sleep and occasionally lock a map for a few
// microseconds; it costs nothing at process exit.
func (rl *ipRateLimiter) cleanupVisitors() {
	for {
		time.Sleep(time.Minute)
		rl.mu.Lock()
		for ip, v := range rl.visitors {
			if time.Since(v.lastSeen) > 10*time.Minute {
				delete(rl.visitors, ip)
			}
		}
		rl.mu.Unlock()
	}
}

// middleware rejects a request with 429 Too Many Requests once its client
// IP has exhausted its token bucket, otherwise passes it through unchanged.
func (rl *ipRateLimiter) middleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !rl.getLimiter(clientIP(r, rl.ipHeader)).Allow() {
			http.Error(w, "too many requests", http.StatusTooManyRequests)
			return
		}
		next.ServeHTTP(w, r)
	})
}

// clientIP resolves the address the rate limiter keys its bucket on.
//
// With header empty (the default) it is the connection's own address
// (r.RemoteAddr) and no request header is read: a caller can send any header
// value, and trusting one would let them get a fresh bucket on every request.
//
// Behind a proxy or tunnel every connection comes from the proxy, so all
// players would share one bucket. An operator can then name the header their
// proxy sets (CLIENT_IP_HEADER, for example CF-Connecting-IP or X-Real-IP).
// This is only safe when the vault can be reached through that proxy alone.
// For a list such as X-Forwarded-For only the last entry is used, the one the
// nearest proxy appended; earlier entries are whatever the caller sent. A
// missing or unreadable value falls back to the connection's own address.
func clientIP(r *http.Request, header string) string {
	if header != "" {
		if values := r.Header.Values(header); len(values) > 0 {
			entries := strings.Split(values[len(values)-1], ",")
			if addr, err := netip.ParseAddr(strings.TrimSpace(entries[len(entries)-1])); err == nil {
				return addr.String()
			}
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		// RemoteAddr didn't parse as host:port (e.g. a test harness that set
		// it to a bare host) -- fall back to the raw value rather than
		// dropping the request's identity down to an empty string, which
		// would bucket every such request together under one shared "".
		return r.RemoteAddr
	}
	return host
}

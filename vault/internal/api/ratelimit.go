package api

import (
	"net"
	"net/http"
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
}

type rateVisitor struct {
	limiter  *rate.Limiter
	lastSeen time.Time
}

// newIPRateLimiter builds a limiter allowing r events per second, sustained,
// per client IP, with bursts up to b. It also starts a background goroutine
// that prunes IPs not seen in a while, so the visitors map doesn't grow
// forever over the process's lifetime -- see cleanupVisitors.
func newIPRateLimiter(r rate.Limit, b int) *ipRateLimiter {
	rl := &ipRateLimiter{
		visitors: make(map[string]*rateVisitor),
		r:        r,
		b:        b,
	}
	go rl.cleanupVisitors()
	return rl
}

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
		if !rl.getLimiter(clientIP(r)).Allow() {
			http.Error(w, "too many requests", http.StatusTooManyRequests)
			return
		}
		next.ServeHTTP(w, r)
	})
}

// clientIP resolves the request's client IP from r.RemoteAddr alone --
// deliberately not X-Forwarded-For or any other proxy-supplied header, even
// though RELEASING.md documents this vault running behind a reverse proxy in
// its self-hosting deployment. Trusting a client-controlled header for the
// value a rate limiter keys its bucket on would let anyone reset their own
// bucket at will by simply sending a different X-Forwarded-For value on
// every request -- worse than having no rate limiter's IP-bucketing at all,
// since it would look like protection while providing none. Honoring that
// header correctly requires knowing which hop is the trusted proxy (so only
// its innermost, proxy-appended entry is trusted, not anything the original
// client sent), and nothing in this codebase currently establishes that
// trust boundary (grepped for X-Forwarded-For handling anywhere in vault/ --
// there is none). r.RemoteAddr is therefore the safe default until a
// trusted-proxy configuration is introduced deliberately, with its own
// review -- see the report for the operational consequence this has for the
// documented reverse-proxy deployment (every request arrives from the
// proxy's own address, not the original client's).
func clientIP(r *http.Request) string {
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

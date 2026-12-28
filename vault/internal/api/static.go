package api

import (
	"io/fs"
	"net/http"
)

// NewStaticHandler serves the embedded dashboard build. Any path that
// doesn't match a file in webFS falls back to index.html so client-side
// routing works.
func NewStaticHandler(webFS fs.FS) http.Handler {
	fileServer := http.FileServer(http.FS(webFS))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		path := r.URL.Path
		// An absolute-form request target ("GET http://host HTTP/1.1") arrives
		// with an empty path.
		if path != "/" && path != "" {
			if f, err := webFS.Open(path[1:]); err == nil {
				f.Close()
				fileServer.ServeHTTP(w, r)
				return
			}
		}
		r.URL.Path = "/"
		fileServer.ServeHTTP(w, r)
	})
}

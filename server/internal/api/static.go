package api

import (
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strings"
)

// staticHandler serves the PWA build. Unknown paths without a file extension
// fall back to index.html so client routes reload. Hashed assets are cached
// for a year; the shell, manifest and service worker are revalidated.
func staticHandler(dir string) http.Handler {
	root := http.Dir(dir)
	files := http.FileServer(root)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			writeError(w, http.StatusMethodNotAllowed, "method_not_allowed", "GET only")
			return
		}
		if strings.Contains(r.URL.Path, "\\") {
			http.NotFound(w, r)
			return
		}
		p := path.Clean("/" + r.URL.Path)
		fi, err := os.Stat(filepath.Join(dir, filepath.FromSlash(p)))
		switch {
		case err != nil && path.Ext(p) == "":
			r = r.Clone(r.Context())
			r.URL.Path = "/"
			p = "/"
		case err == nil && fi.IsDir() && p != "/":
			// No directory listings.
			http.NotFound(w, r)
			return
		}
		switch {
		case strings.HasPrefix(p, "/assets/"):
			w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
		default:
			w.Header().Set("Cache-Control", "no-cache")
		}
		files.ServeHTTP(w, r)
	})
}

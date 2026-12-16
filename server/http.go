package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strings"
	"time"

	"github.com/modelcontextprotocol/go-sdk/auth"
	"github.com/modelcontextprotocol/go-sdk/mcp"
	"github.com/modelcontextprotocol/go-sdk/oauthex"
)

const readScope = "health:read"
const maxDayBytes = 8 << 20

type OAuth struct {
	Resource, Issuer, Endpoint, ClientID, Secret, Owner string
}

func validHTTPS(raw string) bool {
	u, err := url.Parse(raw)
	return err == nil && u.Scheme == "https" && u.Hostname() != "" && u.User == nil && u.Fragment == "" && u.RawQuery == ""
}

func readOAuth() (*OAuth, error) {
	o := &OAuth{os.Getenv("HB_RESOURCE"), os.Getenv("HB_ISSUER"), os.Getenv("HB_INTROSPECTION_URL"), os.Getenv("HB_CLIENT_ID"), os.Getenv("HB_CLIENT_SECRET"), os.Getenv("HB_OWNER_SUBJECT")}
	if *o == (OAuth{}) {
		return nil, nil
	}
	if !validHTTPS(o.Resource) || !strings.HasSuffix(o.Resource, "/mcp") || !validHTTPS(o.Issuer) || !validHTTPS(o.Endpoint) || o.ClientID == "" || o.Secret == "" || o.Owner == "" {
		return nil, errors.New("supply the full OAuth configuration, including an HTTPS resource ending in /mcp")
	}
	return o, nil
}

type audience []string

func (a *audience) UnmarshalJSON(raw []byte) error {
	var one string
	if err := json.Unmarshal(raw, &one); err == nil {
		*a = []string{one}
		return nil
	}
	var many []string
	if err := json.Unmarshal(raw, &many); err != nil {
		return err
	}
	*a = many
	return nil
}

var issuerClient = &http.Client{Timeout: 8 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

func (o OAuth) verify(ctx context.Context, token string) (*auth.TokenInfo, error) {
	form := url.Values{"token": {token}, "token_type_hint": {"access_token"}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, o.Endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, auth.ErrInvalidToken
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.SetBasicAuth(o.ClientID, o.Secret)
	res, err := issuerClient.Do(req)
	if err != nil {
		return nil, auth.ErrInvalidToken
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil, auth.ErrInvalidToken
	}
	var c struct {
		Active          bool
		Sub, Iss, Scope string
		TokenType       string `json:"token_type"`
		Aud             audience
		Exp, Nbf        int64
	}
	if err = json.NewDecoder(io.LimitReader(res.Body, 32768)).Decode(&c); err != nil || !c.Active ||
		c.Sub != o.Owner || c.Iss != "" && c.Iss != o.Issuer || !slices.Contains(c.Aud, o.Resource) ||
		c.Exp <= time.Now().Unix() || c.Nbf > time.Now().Unix() || c.TokenType != "" && !strings.EqualFold(c.TokenType, "Bearer") {
		return nil, auth.ErrInvalidToken
	}
	return &auth.TokenInfo{Scopes: strings.Fields(c.Scope), Expiration: time.Unix(c.Exp, 0), UserID: c.Sub}, nil
}

func same(a, b string) bool { return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1 }

func newHandler(s *Store, upload, read string, oauth *OAuth) (http.Handler, error) {
	validToken := func(value string) bool {
		return len(value) >= 32 && !strings.ContainsAny(value, " \t\r\n")
	}
	if !validToken(upload) || read != "" && (!validToken(read) || same(read, upload)) || read == "" && oauth == nil {
		return nil, errors.New("configure distinct upload and read credentials of at least 32 characters, or OAuth for reading")
	}
	mux := http.NewServeMux()
	var origin string
	options := &auth.RequireBearerTokenOptions{Scopes: []string{readScope}, AllowMissingExpiration: read != ""}
	if oauth != nil {
		resource, _ := url.Parse(oauth.Resource)
		origin = resource.Scheme + "://" + resource.Host
		metaPath := "/.well-known/oauth-protected-resource" + resource.Path
		options.ResourceMetadataURL = origin + metaPath
		meta := auth.ProtectedResourceMetadataHandler(&oauthex.ProtectedResourceMetadata{
			Resource: oauth.Resource, AuthorizationServers: []string{oauth.Issuer}, ScopesSupported: []string{readScope}, BearerMethodsSupported: []string{"header"},
		})
		mux.Handle("GET "+metaPath, meta)
		mux.Handle("GET /.well-known/oauth-protected-resource", meta)
	}
	verify := func(ctx context.Context, token string, _ *http.Request) (*auth.TokenInfo, error) {
		if read != "" && same(token, read) {
			return &auth.TokenInfo{UserID: "owner", Scopes: []string{readScope}}, nil
		}
		if oauth == nil || same(token, upload) {
			return nil, auth.ErrInvalidToken
		}
		return oauth.verify(ctx, token)
	}
	server := newMCP(s)
	transport := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return server }, &mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true})
	mux.Handle("/mcp", auth.RequireBearerToken(verify, options)(transport))
	acceptDay := func(w http.ResponseWriter, r *http.Request) {
		if !same(r.Header.Get("Authorization"), "Bearer "+upload) {
			w.Header().Set("WWW-Authenticate", "Bearer")
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		var d Snapshot
		dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxDayBytes))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&d); err != nil || dec.Decode(&struct{}{}) != io.EOF || !d.valid(time.Now()) {
			http.Error(w, "invalid daily snapshot", http.StatusBadRequest)
			return
		}
		if r.Method == http.MethodPut {
			if err := s.put(r.Context(), d); err != nil {
				http.Error(w, "storage unavailable", http.StatusServiceUnavailable)
				return
			}
		}
		w.WriteHeader(http.StatusNoContent)
	}
	mux.HandleFunc("PUT /v1/days", acceptDay)
	// Pairing checks exercise authentication and the same decoder without storing a row.
	mux.HandleFunc("POST /v1/validate", acceptDay)
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNoContent) })
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if v := r.Header.Get("Origin"); v != "" && v != origin {
			http.Error(w, "origin denied", http.StatusForbidden)
			return
		}
		if r.URL.Path != "/v1/days" && r.URL.Path != "/v1/validate" {
			r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
		}
		mux.ServeHTTP(w, r)
	}), nil
}

func checkListen(addr string) error {
	host, port, err := net.SplitHostPort(addr)
	if err != nil || port == "" || host != "127.0.0.1" && host != "::1" {
		return errors.New("HB_LISTEN must use a loopback IP and port")
	}
	return nil
}

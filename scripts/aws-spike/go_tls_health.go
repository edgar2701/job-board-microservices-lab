package main

import (
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net/http"
	"os"
)

func main() {
	pem, _ := os.ReadFile("/certs/ca.pem")
	pool := x509.NewCertPool()
	pool.AppendCertsFromPEM(pem)
	cl := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: pool}}}
	r, err := cl.Get("https://127.0.0.1:9297/__admin/health")
	if err != nil { fmt.Println("ERR", err); os.Exit(1) }
	b, _ := io.ReadAll(r.Body)
	fmt.Println("go health", r.StatusCode, string(b))
}

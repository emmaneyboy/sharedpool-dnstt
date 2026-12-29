package socks5

import (
	"bytes"
	"strings"
	"testing"
)

// HEV's mapdns sends hostnames (ATYP domain) for TCP, so these must survive a
// write/read round trip.
func TestRequestRoundTrip(t *testing.T) {
	for _, dest := range []Addr{
		{Atyp: AtypDomain, Host: "a.io", Port: 80},
		{Atyp: AtypDomain, Host: "www.google.com", Port: 443},
		{Atyp: AtypDomain, Host: strings.Repeat("a", 63) + ".example.com", Port: 65535},
		{Atyp: AtypIPv4, Host: "1.2.3.4", Port: 53},
		{Atyp: AtypIPv6, Host: "2001:db8::1", Port: 443},
	} {
		var buf bytes.Buffer
		if err := WriteRequest(&buf, CmdConnect, dest); err != nil {
			t.Fatal(err)
		}
		got, err := ReadRequest(&buf)
		if err != nil {
			t.Fatalf("%s: %v", dest.Host, err)
		}
		if got.Dest != dest || buf.Len() != 0 {
			t.Fatalf("got %+v (%d bytes left), want %+v", got.Dest, buf.Len(), dest)
		}
	}
}

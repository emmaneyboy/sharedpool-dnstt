// Package clone implements one fault-isolated dnstt + SSH dynamic-forward data
// path: a DNS tunnel router backed by the shared resolver pool, a Noise/KCP/smux
// tunnel, SSH authentication, and a clone-local SOCKS5 upstream that the local
// balancer can multiplex.
package clone

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net"
	"strconv"
	"strings"
	"time"
	"unicode"

	"github.com/sharedpool/dnstt-android/go-core/internal/dnstt/dns"
	dnsttnoise "github.com/sharedpool/dnstt-android/go-core/internal/dnstt/noise"
	"golang.org/x/crypto/ssh"
)

const (
	DefaultUDPGWHost       = "127.0.0.1"
	DefaultUDPGWPort       = 7300
	DefaultSSHTimeoutMs    = 15000
	DefaultDialTimeoutMs   = 15000
	DefaultKeepAliveSec    = 20
	minTunnelMTU           = 80
)

// SSHConfig holds the SSH server endpoint and credentials for one clone. The
// SSH connection itself always runs inside the dnstt tunnel.
type SSHConfig struct {
	Addr                 string `json:"addr"`
	User                 string `json:"user"`
	Password             string `json:"password,omitempty"`
	PrivateKey           string `json:"privateKey,omitempty"`
	HostKeySHA256        string `json:"hostKeySha256,omitempty"`
	HostKeyAuthorizedKey string `json:"hostKeyAuthorizedKey,omitempty"`
	AllowInsecureHostKey bool   `json:"allowInsecureHostKey,omitempty"`
	TimeoutMs            int    `json:"timeoutMs,omitempty"`
}

// UDPGWConfig selects the badvpn udpgw endpoint reached through SSH
// direct-tcpip. The default is a udpgw server listening on the SSH host's
// loopback interface.
type UDPGWConfig struct {
	Host string `json:"host,omitempty"`
	Port int    `json:"port,omitempty"`
	// DisableDomainResolve disables resolving HEV-mapped domain names before
	// handing UDP datagrams to badvpn udpgw (which only accepts IP literals).
	DisableDomainResolve bool `json:"disableDomainResolve,omitempty"`
}

// Config is the JSON description of a clone used by the engine API, the
// balancer registry and persistent Android storage.
type Config struct {
	ID        string      `json:"id"`
	Name      string      `json:"name,omitempty"`
	Domain    string      `json:"domain"`
	PublicKey string      `json:"publicKey"`
	SSH       SSHConfig   `json:"ssh"`
	UDPGW     UDPGWConfig `json:"udpgw"`
}

// Normalize trims whitespace, lowercases identifiers and fills defaults.
func (c Config) Normalize() Config {
	c.ID = strings.TrimSpace(c.ID)
	c.Name = strings.TrimSpace(c.Name)
	if c.Name == "" {
		c.Name = c.ID
	}
	c.Domain = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(c.Domain)), ".")
	c.PublicKey = strings.ToLower(strings.TrimSpace(c.PublicKey))
	c.SSH.Addr = strings.TrimSpace(c.SSH.Addr)
	c.SSH.User = strings.TrimSpace(c.SSH.User)
	c.SSH.HostKeySHA256 = strings.TrimSpace(c.SSH.HostKeySHA256)
	if c.SSH.TimeoutMs == 0 {
		c.SSH.TimeoutMs = DefaultSSHTimeoutMs
	}
	c.UDPGW.Host = strings.TrimSpace(c.UDPGW.Host)
	if c.UDPGW.Host == "" {
		c.UDPGW.Host = DefaultUDPGWHost
	}
	if c.UDPGW.Port == 0 {
		c.UDPGW.Port = DefaultUDPGWPort
	}
	return c
}

// Validate checks every field without contacting the network.
func (c Config) Validate() error {
	if c.ID == "" || len(c.ID) > 64 {
		return fmt.Errorf("clone: id must be 1-64 characters")
	}
	if strings.IndexFunc(c.ID, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r) || !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_' || r == '.')
	}) >= 0 {
		return fmt.Errorf("clone: id %q may only contain letters, digits, '-', '_' and '.'", c.ID)
	}
	if len(c.Name) > 80 {
		return fmt.Errorf("clone: name is too long")
	}
	domain, err := dns.ParseName(c.Domain)
	if err != nil {
		return fmt.Errorf("clone: invalid tunnel domain %q: %w", c.Domain, err)
	}
	if len(domain) == 0 {
		return fmt.Errorf("clone: tunnel domain is required")
	}
	// dnstt's ParseName only enforces DNS wire length limits; restrict the
	// configured tunnel zone to ordinary hostname labels so typos and control
	// characters are rejected before any query is built.
	for _, label := range domain {
		for _, b := range label {
			if (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || b == '-' || b == '_' {
				continue
			}
			return fmt.Errorf("clone: invalid tunnel domain %q: labels may only contain letters, digits, '-' and '_'", c.Domain)
		}
	}
	if mtu := tunnelMTU(domain); mtu < minTunnelMTU {
		return fmt.Errorf("clone: tunnel domain %q leaves only %d bytes of payload (minimum %d)", c.Domain, mtu, minTunnelMTU)
	}
	key, err := dnsttnoise.DecodeKey(c.PublicKey)
	if err != nil || len(key) != dnsttnoise.KeyLen {
		return fmt.Errorf("clone: publicKey must be a 64-character hex dnstt server public key")
	}
	if err := validateSSHConfig(c.SSH); err != nil {
		return err
	}
	if strings.ContainsAny(c.UDPGW.Host, " \t\r\n/\\") || c.UDPGW.Host == "" {
		return fmt.Errorf("clone: invalid udpgw host %q", c.UDPGW.Host)
	}
	if c.UDPGW.Port < 1 || c.UDPGW.Port > 65535 {
		return fmt.Errorf("clone: udpgw port must be in [1, 65535]")
	}
	if c.SSH.TimeoutMs < 1000 || c.SSH.TimeoutMs > 120000 {
		return fmt.Errorf("clone: ssh timeoutMs must be in [1000, 120000]")
	}
	return nil
}

func validateSSHConfig(s SSHConfig) error {
	host, port, err := net.SplitHostPort(s.Addr)
	if err != nil || strings.TrimSpace(host) == "" {
		return fmt.Errorf("clone: ssh.addr must be host:port")
	}
	if _, err := strconv.ParseUint(port, 10, 16); err != nil {
		return fmt.Errorf("clone: ssh.addr has an invalid port")
	}
	if host == "" {
		return fmt.Errorf("clone: ssh.addr host is required")
	}
	if strings.IndexFunc(host, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r)
	}) >= 0 {
		return fmt.Errorf("clone: ssh.addr contains invalid characters")
	}
	if s.User == "" {
		return fmt.Errorf("clone: ssh.user is required")
	}
	if s.Password == "" && strings.TrimSpace(s.PrivateKey) == "" {
		return fmt.Errorf("clone: ssh.password or ssh.privateKey is required")
	}
	if strings.TrimSpace(s.PrivateKey) != "" {
		if _, err := ssh.ParsePrivateKey([]byte(s.PrivateKey)); err != nil {
			// Do not echo key material in the error.
			return fmt.Errorf("clone: ssh.privateKey could not be parsed (unencrypted PEM/OpenSSH key required)")
		}
	}
	if !s.AllowInsecureHostKey && s.HostKeySHA256 == "" && strings.TrimSpace(s.HostKeyAuthorizedKey) == "" {
		return fmt.Errorf("clone: pin the SSH host key with ssh.hostKeySha256 or ssh.hostKeyAuthorizedKey, or explicitly set ssh.allowInsecureHostKey")
	}
	if s.HostKeySHA256 != "" && !validHostKeyFingerprint(s.HostKeySHA256) {
		return fmt.Errorf("clone: ssh.hostKeySha256 must be a SHA256 fingerprint (base64) or 64 hex characters")
	}
	if strings.TrimSpace(s.HostKeyAuthorizedKey) != "" {
		if _, _, _, _, err := ssh.ParseAuthorizedKey([]byte(s.HostKeyAuthorizedKey)); err != nil {
			return fmt.Errorf("clone: ssh.hostKeyAuthorizedKey is not a valid authorized_keys line")
		}
	}
	return nil
}

func normalizeFingerprint(s string) string {
	s = strings.TrimSpace(s)
	s = strings.TrimPrefix(s, "SHA256:")
	return strings.TrimRight(s, "=")
}

// hexDecodeLoose accepts a 64-char hex SHA-256 digest as an alternative to the
// OpenSSH base64 fingerprint (some tools print colon-separated hex).
func hexDecodeLoose(s string) ([]byte, error) {
	s = strings.ReplaceAll(strings.ReplaceAll(strings.TrimSpace(s), ":", ""), " ", "")
	s = strings.ToLower(s)
	return hex.DecodeString(s)
}

// validHostKeyFingerprint accepts an OpenSSH SHA256 fingerprint (standard
// base64, optional "SHA256:" prefix and "=" padding) or a 64-character hex
// digest (colon/space separators allowed).
func validHostKeyFingerprint(s string) bool {
	fp := normalizeFingerprint(s)
	if decoded, err := hexDecodeLoose(fp); err == nil && len(decoded) == sha256.Size {
		return true
	}
	if decoded, err := base64.RawStdEncoding.DecodeString(strings.TrimRight(fp, "=")); err == nil && len(decoded) == sha256.Size {
		return true
	}
	return false
}

func matchHostKeyFingerprint(want string, key ssh.PublicKey) bool {
	wantNorm := normalizeFingerprint(want)
	got := normalizeFingerprint(ssh.FingerprintSHA256(key))
	if got != "" && got == wantNorm {
		return true
	}
	if raw, err := hexDecodeLoose(normalizeFingerprint(want)); err == nil && len(raw) == sha256.Size {
		sum := sha256.Sum256(key.Marshal())
		return string(sum[:]) == string(raw)
	}
	return false
}

// cloneDialTimeout is the per-stream SSH channel open timeout.
func cloneDialTimeout() time.Duration { return DefaultDialTimeoutMs * time.Millisecond }

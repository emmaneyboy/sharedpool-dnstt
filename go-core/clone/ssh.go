package clone

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net"
	"strings"
	"time"

	"golang.org/x/crypto/ssh"
)

// buildSSHClientConfig assembles authentication and host-key verification for
// one clone. Private keys are parsed here and never logged.
func buildSSHClientConfig(cfg Config) (*ssh.ClientConfig, error) {
	var auths []ssh.AuthMethod
	if cfg.SSH.Password != "" {
		auths = append(auths, ssh.Password(cfg.SSH.Password))
	}
	if key := strings.TrimSpace(cfg.SSH.PrivateKey); key != "" {
		signer, err := ssh.ParsePrivateKey([]byte(key))
		if err != nil {
			return nil, errors.New("ssh.privateKey could not be parsed (unencrypted PEM/OpenSSH key required)")
		}
		auths = append(auths, ssh.PublicKeys(signer))
	}
	if len(auths) == 0 {
		return nil, errors.New("ssh: no authentication method configured")
	}

	var hostKeyCallback ssh.HostKeyCallback
	if cfg.SSH.AllowInsecureHostKey {
		hostKeyCallback = ssh.InsecureIgnoreHostKey()
	} else {
		var pinned ssh.PublicKey
		if line := strings.TrimSpace(cfg.SSH.HostKeyAuthorizedKey); line != "" {
			key, _, _, _, err := ssh.ParseAuthorizedKey([]byte(line))
			if err != nil {
				return nil, errors.New("ssh.hostKeyAuthorizedKey is not a valid authorized_keys line")
			}
			pinned = key
		}
		wantFP := cfg.SSH.HostKeySHA256
		if pinned == nil && wantFP == "" {
			return nil, errors.New("ssh: host key pinning required unless allowInsecureHostKey is set")
		}
		hostKeyCallback = func(hostname string, remote net.Addr, key ssh.PublicKey) error {
			if pinned != nil && bytes.Equal(pinned.Marshal(), key.Marshal()) {
				return nil
			}
			if wantFP != "" && matchHostKeyFingerprint(wantFP, key) {
				return nil
			}
			return fmt.Errorf("ssh: host key mismatch for %s (presented %s)", hostname, ssh.FingerprintSHA256(key))
		}
	}

	timeout := time.Duration(cfg.SSH.TimeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = DefaultSSHTimeoutMs * time.Millisecond
	}
	return &ssh.ClientConfig{
		User:            cfg.SSH.User,
		Auth:            auths,
		HostKeyCallback: hostKeyCallback,
		Timeout:         timeout,
		ClientVersion:   "SSH-2.0-sharedpool-dnstt",
	}, nil
}

// sendKeepalive asks the SSH server to confirm liveness. A failure triggers a
// single-clone reconnect; it never affects the shared pool or sibling clones.
func sendKeepalive(ctx context.Context, client *ssh.Client, timeout time.Duration) error {
	if client == nil {
		return errors.New("ssh: client is nil")
	}
	done := make(chan error, 1)
	go func() {
		_, _, err := client.SendRequest("keepalive@openssh.com", true, nil)
		done <- err
	}()
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case err := <-done:
		return err
	case <-timer.C:
		return errors.New("ssh keepalive timed out")
	case <-ctx.Done():
		return ctx.Err()
	}
}

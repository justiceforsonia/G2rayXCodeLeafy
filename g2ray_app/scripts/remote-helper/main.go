// Command g2ray-remote runs one shell script inside a running GitHub Codespace and
// can rebuild its container. The Android app uses it, because GitHub's public API can
// do neither. It speaks the same protocol as "gh codespace ssh" and "gh codespace rebuild".
//
// The request is one JSON document on stdin, so that no token appears in a process list.
// Every line on stdout is one JSON event.
package main

import (
	"bufio"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/cli/cli/v2/internal/codespaces/api"
	"github.com/cli/cli/v2/internal/codespaces/connection"
	"github.com/cli/cli/v2/internal/codespaces/portforwarder"
	"github.com/cli/cli/v2/internal/codespaces/rpc"
	"golang.org/x/crypto/ssh"
)

const (
	// A script that ends with this code asks for a new container.
	rebuildExitCode = 42
	maxLine         = 4096
	maxInput        = 256 * 1024
)

var namePattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9-]{0,127}$`)

type request struct {
	Token          string `json:"token"`
	Codespace      string `json:"codespace"`
	Script         string `json:"script"`
	TimeoutSeconds int    `json:"timeoutSeconds"`
	TempDir        string `json:"tempDir"`
}

type event struct {
	Event string `json:"event"`          // "phase", "line", "exit", "rebuild" or "error"
	Text  string `json:"text,omitempty"` // phase name, output line or error message
	Code  int    `json:"code,omitempty"` // exit code of the script, or HTTP status of an error
}

var printing sync.Mutex

func emit(e event) {
	printing.Lock()
	defer printing.Unlock()
	_ = json.NewEncoder(os.Stdout).Encode(e)
}

type httpError struct {
	status int
	needs  string
}

func (e *httpError) Error() string {
	if e.needs != "" {
		return "GitHub refused this token: " + e.needs
	}
	return fmt.Sprintf("GitHub answered HTTP %d", e.status)
}

func main() {
	var in request
	decoder := json.NewDecoder(io.LimitReader(os.Stdin, maxInput))
	if err := decoder.Decode(&in); err != nil || in.Token == "" || !namePattern.MatchString(in.Codespace) || in.Script == "" {
		emit(event{Event: "error", Text: "invalid request"})
		os.Exit(2)
	}
	if in.TimeoutSeconds <= 0 || in.TimeoutSeconds > 1800 {
		in.TimeoutSeconds = 300
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(in.TimeoutSeconds)*time.Second)
	defer cancel()
	// The app closes stdin to cancel. Without this, an abandoned helper would live on.
	go func() {
		_, _ = io.Copy(io.Discard, io.MultiReader(decoder.Buffered(), os.Stdin))
		cancel()
	}()
	if err := run(ctx, in); err != nil {
		var refused *httpError
		code := 0
		if errors.As(err, &refused) {
			code = refused.status
		}
		if ctx.Err() == context.DeadlineExceeded {
			err = errors.New("timed out")
		}
		emit(event{Event: "error", Text: strings.ReplaceAll(err.Error(), in.Token, "***"), Code: code})
		os.Exit(1)
	}
}

func run(ctx context.Context, in request) error {
	client := &http.Client{Timeout: 30 * time.Second}
	emit(event{Event: "phase", Text: "lookup"})
	var space *api.Codespace
	err := again(ctx, func() (err error) { space, err = lookup(ctx, client, in); return })
	if err != nil {
		return err
	}
	if space.State != api.CodespaceStateAvailable {
		return fmt.Errorf("the Codespace is not running (%s)", space.State)
	}
	if space.Connection.TunnelProperties.ConnectAccessToken == "" {
		return &httpError{status: http.StatusForbidden, needs: "it cannot open a connection to the Codespace"}
	}

	emit(event{Event: "phase", Text: "connect"})
	var conn *connection.CodespaceConnection
	err = again(ctx, func() (err error) { conn, err = connection.NewCodespaceConnection(ctx, space, client); return })
	if err != nil {
		return err
	}
	defer conn.Close()
	forward, err := portforwarder.NewPortForwarder(ctx, conn)
	if err != nil {
		return err
	}
	defer forward.Close()
	invoker, err := rpc.CreateInvoker(ctx, forward)
	if err != nil {
		return err
	}
	defer invoker.Close()

	code, err := execute(ctx, in, forward, invoker)
	if err != nil {
		return err
	}
	if code == rebuildExitCode {
		emit(event{Event: "phase", Text: "rebuild"})
		if err := invoker.RebuildContainer(ctx, false); err != nil {
			return err
		}
		emit(event{Event: "rebuild"})
	}
	emit(event{Event: "exit", Code: code})
	return nil
}

// again repeats a request that has no side effect, because mobile connections fail now and then.
func again(ctx context.Context, request func() error) error {
	for attempt := 1; ; attempt++ {
		err := request()
		var refused *httpError
		if err == nil || attempt == 4 || ctx.Err() != nil || (errors.As(err, &refused) && refused.status < 500) {
			return err
		}
		select {
		case <-ctx.Done():
			return err
		case <-time.After(time.Duration(attempt) * time.Second):
		}
	}
}

// lookup asks for the connection details, which GitHub adds only for "internal" requests.
func lookup(ctx context.Context, client *http.Client, in request) (*api.Codespace, error) {
	target := "https://api.github.com/user/codespaces/" + url.PathEscape(in.Codespace) + "?internal=true&refresh=true"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+in.Token)
	req.Header.Set("Accept", "application/vnd.github.v3+json")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		refused := &httpError{status: resp.StatusCode}
		if scopes := resp.Header.Get("X-OAuth-Scopes"); resp.StatusCode == http.StatusForbidden && scopes != "" &&
			!strings.Contains(scopes, "codespace") {
			refused.needs = "it lacks the \"codespace\" scope"
		}
		return nil, refused
	}
	var space api.Codespace
	if err := json.NewDecoder(io.LimitReader(resp.Body, 4<<20)).Decode(&space); err != nil {
		return nil, fmt.Errorf("unreadable answer from GitHub: %w", err)
	}
	if space.Name != in.Codespace {
		return nil, errors.New("GitHub answered for another Codespace")
	}
	return &space, nil
}

// execute runs the script over SSH with a key that exists only for this call.
func execute(ctx context.Context, in request, forward portforwarder.PortForwarder, invoker rpc.Invoker) (int, error) {
	public, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return 0, err
	}
	signer, err := ssh.NewSignerFromKey(private)
	if err != nil {
		return 0, err
	}
	authorized, err := ssh.NewPublicKey(public)
	if err != nil {
		return 0, err
	}
	dir, err := os.MkdirTemp(in.TempDir, "g2ray-remote-")
	if err != nil {
		return 0, err
	}
	defer os.RemoveAll(dir)
	keyFile := filepath.Join(dir, "key.pub")
	if err := os.WriteFile(keyFile, ssh.MarshalAuthorizedKey(authorized), 0o600); err != nil {
		return 0, err
	}
	port, user, err := invoker.StartSSHServerWithOptions(ctx, rpc.StartSSHServerOptions{UserPublicKeyFile: keyFile})
	if err != nil {
		return 0, err
	}
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return 0, err
	}
	defer listener.Close()
	tunnel := make(chan error, 1)
	go func() {
		opts := portforwarder.ForwardPortOpts{Port: port, Internal: true, KeepAlive: true}
		tunnel <- forward.ForwardPortToListener(ctx, opts, listener)
		_ = listener.Close()
	}()
	invoker.KeepAlive()
	local, err := (&net.Dialer{}).DialContext(ctx, "tcp4", listener.Addr().String())
	if err != nil {
		return 0, err
	}
	defer local.Close()
	go func() {
		<-ctx.Done()
		_ = local.Close()
	}()
	// The tunnel already authenticated the Codespace; its host key changes with every container.
	session, chans, reqs, err := ssh.NewClientConn(local, "codespace", &ssh.ClientConfig{
		User: user, Auth: []ssh.AuthMethod{ssh.PublicKeys(signer)}, HostKeyCallback: ssh.InsecureIgnoreHostKey(),
	})
	if err != nil {
		select {
		case cause := <-tunnel:
			err = errors.Join(err, cause)
		default:
		}
		return 0, fmt.Errorf("SSH: %w", err)
	}
	client := ssh.NewClient(session, chans, reqs)
	defer client.Close()
	shell, err := client.NewSession()
	if err != nil {
		return 0, err
	}
	defer shell.Close()

	emit(event{Event: "phase", Text: "run"})
	shell.Stdin = strings.NewReader(in.Script)
	reader, writer := io.Pipe()
	shell.Stdout, shell.Stderr = writer, writer
	done := make(chan struct{})
	go func() {
		defer close(done)
		lines := bufio.NewReaderSize(reader, maxLine)
		for {
			line, _, err := lines.ReadLine()
			if len(line) > 0 {
				emit(event{Event: "line", Text: strings.ToValidUTF8(string(line), "?")})
			}
			if err != nil {
				return
			}
		}
	}()
	err = shell.Run("bash -l -s")
	_ = writer.Close()
	<-done
	var failed *ssh.ExitError
	if errors.As(err, &failed) {
		return failed.ExitStatus(), nil
	}
	return 0, err
}

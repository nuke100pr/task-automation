// Package resp is a minimal Redis client speaking the RESP2 protocol over a small connection pool.
// It implements only what the gateway needs (EVAL, GET, SET, PING) so the gateway has no
// third-party dependencies.
package resp

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"time"
)

// ErrNil is returned for a Redis nil reply (missing key, SET NX that did not set).
var ErrNil = errors.New("redis: nil")

// RedisError is an error reply from the server ("-ERR ...").
type RedisError string

func (e RedisError) Error() string { return "redis: " + string(e) }

type conn struct {
	c  net.Conn
	rw *bufio.ReadWriter
}

// Client is safe for concurrent use. Connections are reused through a buffered channel.
type Client struct {
	addr     string
	password string
	timeout  time.Duration
	pool     chan *conn
}

func New(addr, password string, poolSize int, timeout time.Duration) *Client {
	return &Client{addr: addr, password: password, timeout: timeout, pool: make(chan *conn, poolSize)}
}

// Do sends one command and returns the decoded reply: string, int64, []any, or nil error with ErrNil.
func (cl *Client) Do(ctx context.Context, args ...string) (any, error) {
	cn, err := cl.get(ctx)
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(cl.timeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	_ = cn.c.SetDeadline(deadline)
	reply, err := roundTrip(cn, args)
	var redisErr RedisError
	if err != nil && !errors.Is(err, ErrNil) && !errors.As(err, &redisErr) {
		_ = cn.c.Close() // connection state unknown: discard it
		return nil, err
	}
	cl.put(cn)
	return reply, err
}

func roundTrip(cn *conn, args []string) (any, error) {
	if err := writeCommand(cn.rw.Writer, args); err != nil {
		return nil, err
	}
	if err := cn.rw.Flush(); err != nil {
		return nil, err
	}
	return readReply(cn.rw.Reader)
}

func (cl *Client) get(ctx context.Context) (*conn, error) {
	select {
	case cn := <-cl.pool:
		return cn, nil
	default:
	}
	d := net.Dialer{Timeout: cl.timeout}
	nc, err := d.DialContext(ctx, "tcp", cl.addr)
	if err != nil {
		return nil, err
	}
	cn := &conn{c: nc, rw: bufio.NewReadWriter(bufio.NewReader(nc), bufio.NewWriter(nc))}
	if cl.password != "" {
		_ = nc.SetDeadline(time.Now().Add(cl.timeout))
		if _, err := roundTrip(cn, []string{"AUTH", cl.password}); err != nil {
			_ = nc.Close()
			return nil, err
		}
	}
	return cn, nil
}

func (cl *Client) put(cn *conn) {
	select {
	case cl.pool <- cn:
	default:
		_ = cn.c.Close()
	}
}

// Close closes idle connections.
func (cl *Client) Close() {
	for {
		select {
		case cn := <-cl.pool:
			_ = cn.c.Close()
		default:
			return
		}
	}
}

func writeCommand(w *bufio.Writer, args []string) error {
	if _, err := fmt.Fprintf(w, "*%d\r\n", len(args)); err != nil {
		return err
	}
	for _, a := range args {
		if _, err := fmt.Fprintf(w, "$%d\r\n%s\r\n", len(a), a); err != nil {
			return err
		}
	}
	return nil
}

const maxBulk = 16 << 20

func readReply(r *bufio.Reader) (any, error) {
	line, err := readLine(r)
	if err != nil {
		return nil, err
	}
	if len(line) == 0 {
		return nil, errors.New("redis: empty reply")
	}
	switch line[0] {
	case '+':
		return line[1:], nil
	case '-':
		return nil, RedisError(line[1:])
	case ':':
		return strconv.ParseInt(line[1:], 10, 64)
	case '$':
		n, err := strconv.Atoi(line[1:])
		if err != nil {
			return nil, err
		}
		if n < 0 {
			return nil, ErrNil
		}
		if n > maxBulk {
			return nil, errors.New("redis: bulk reply too large")
		}
		buf := make([]byte, n+2)
		if _, err := io.ReadFull(r, buf); err != nil {
			return nil, err
		}
		return string(buf[:n]), nil
	case '*':
		n, err := strconv.Atoi(line[1:])
		if err != nil {
			return nil, err
		}
		if n < 0 {
			return nil, ErrNil
		}
		out := make([]any, 0, n)
		for i := 0; i < n; i++ {
			v, err := readReply(r)
			if err != nil && !errors.Is(err, ErrNil) {
				return nil, err
			}
			out = append(out, v)
		}
		return out, nil
	default:
		return nil, fmt.Errorf("redis: unexpected reply type %q", line[0])
	}
}

func readLine(r *bufio.Reader) (string, error) {
	line, err := r.ReadString('\n')
	if err != nil {
		return "", err
	}
	if len(line) < 2 || line[len(line)-2] != '\r' {
		return "", errors.New("redis: malformed line")
	}
	return line[:len(line)-2], nil
}

// Int converts an integer reply.
func Int(v any, err error) (int64, error) {
	if err != nil {
		return 0, err
	}
	n, ok := v.(int64)
	if !ok {
		return 0, fmt.Errorf("redis: expected integer, got %T", v)
	}
	return n, nil
}

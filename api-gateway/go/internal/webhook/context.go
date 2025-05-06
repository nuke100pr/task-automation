package webhook

import (
	"context"
	"net/http"
	"time"
)

// contextWithTimeout bounds the backend call but is detached from client cancellation: once the
// sender has delivered the body we finish handing it over even if the sender hangs up.
func contextWithTimeout(r *http.Request, d time.Duration) (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.WithoutCancel(r.Context()), d)
}

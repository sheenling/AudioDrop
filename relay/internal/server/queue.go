package server

import (
	"fmt"
	"time"

	"google.golang.org/protobuf/proto"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/wire"
)

// Outbound queue policy
//
// Every connection has one writer goroutine that drains two queues:
//
//   - ctrl: control frames (FIFO, unbounded in practice because it is only
//     bounded by protocol events, never by media rate). Control frames always
//     have priority over media frames.
//   - mediaRing: a bounded ring of media frames (default 40). When it is full
//     the OLDEST queued media frame is dropped, c.dropped is incremented and
//     the new frame is appended. Enqueueing never blocks, so a slow subscriber
//     can never stall a publisher or other subscribers.
//
// Closing (c.fail) flushes remaining control frames (ERROR first) and then
// closes the TCP connection; queued media frames are discarded.

// maxControlQueueFrames bounds the control queue. Normal traffic is a handful of frames
// (WELCOME, PONG, STREAM_EVENT, PUBLISH_RESULT); an authenticated client that floods PINGs
// without reading the PONGs (or otherwise stalls its reads) must not grow the queue without
// bound: every PING queues a PONG while the writer is stuck on the previous write.
const maxControlQueueFrames = 128

// sendControl enqueues a pre-built control frame. It never blocks. When the control queue is
// full the connection is closed instead: the queue is replaced by one ERROR frame that the
// writer's normal closing path flushes (bounded by errorFlushTimeout) before teardown.
func (c *conn) sendControl(frame []byte) {
	c.qmu.Lock()
	if c.qclosed || c.closing {
		c.qmu.Unlock()
		return
	}
	if len(c.ctrl) >= maxControlQueueFrames {
		c.closing = true
		c.closingAt = time.Now()
		c.ctrl = [][]byte{errorFrame(pb.Error_TIMEOUT, "control queue overflow: client is not reading")}
		c.qcond.Broadcast()
		c.qmu.Unlock()
		c.srv.log.Warn("control queue overflow; closing connection",
			"session", c.sessionID, "remote", c.remote, "queued", maxControlQueueFrames)
		return
	}
	c.ctrl = append(c.ctrl, frame)
	c.qcond.Signal()
	c.qmu.Unlock()
}

// sendProto marshals msg and enqueues it as frame type typ.
func (c *conn) sendProto(typ byte, msg proto.Message) error {
	body, err := proto.Marshal(msg)
	if err != nil {
		return err
	}
	if len(body)+1 > wire.MaxFrameBytes {
		return fmt.Errorf("control frame type 0x%02x too large: %d bytes", typ, len(body)+1)
	}
	c.sendControl(wire.BuildFrame(typ, body))
	return nil
}

// enqueueMedia appends a media frame to the bounded ring, dropping the oldest
// frame when the ring is full.
func (c *conn) enqueueMedia(frame []byte) {
	c.qmu.Lock()
	if c.qclosed || c.closing {
		c.qmu.Unlock()
		return
	}
	if c.mediaCap <= 0 {
		c.qmu.Unlock()
		return
	}
	if c.mediaCount == c.mediaCap {
		// Drop the oldest media frame.
		c.mediaRing[c.mediaHead] = nil
		c.mediaHead = (c.mediaHead + 1) % c.mediaCap
		c.mediaCount--
		c.dropped.Add(1)
	}
	tail := (c.mediaHead + c.mediaCount) % c.mediaCap
	c.mediaRing[tail] = frame
	c.mediaCount++
	c.qcond.Signal()
	c.qmu.Unlock()
}

// fail queues ERROR{code, message} at the front of the control queue, marks
// the connection as closing and wakes the writer, which flushes remaining
// control frames and closes the socket. Subsequent calls are no-ops.
func (c *conn) fail(code pb.Error_Code, msg string) {
	frame := errorFrame(code, msg)
	c.qmu.Lock()
	if c.closing || c.qclosed {
		c.qmu.Unlock()
		return
	}
	c.closing = true
	c.closingAt = time.Now()
	// Put ERROR ahead of any queued control frames so the peer learns why the
	// connection is going away as early as possible.
	c.ctrl = append([][]byte{frame}, c.ctrl...)
	c.qcond.Broadcast()
	c.qmu.Unlock()
	// A write already in flight was started with the normal 10 s write timeout;
	// cap it at the error-flush deadline so a stalled peer cannot delay the
	// ERROR/GONE cleanup by the whole write timeout (net.Conn deadlines are
	// safe to update while a Write is blocked).
	if c.tls != nil {
		_ = c.tls.SetWriteDeadline(time.Now().Add(errorFlushTimeout))
	}
	c.srv.log.Warn("connection error", "session", c.sessionID, "code", code.String(), "message", msg)
}

// isClosing reports whether the connection is closing or already closed.
func (c *conn) isClosing() bool {
	c.qmu.Lock()
	defer c.qmu.Unlock()
	return c.closing || c.qclosed
}

// writeLoop is the only goroutine that writes to the TLS connection.
func (c *conn) writeLoop() {
	defer close(c.writerDone)
	writeTimeout := c.srv.opts.WriteTimeout
	// closingAt (set when fail() marks the connection closing) bounds the whole ERROR flush,
	// not each queued frame separately, and starts from the moment closing was requested —
	// even if a write was already in flight at that time.
	for {
		c.qmu.Lock()
		for len(c.ctrl) == 0 && c.mediaCount == 0 && !c.closing && !c.qclosed {
			c.qcond.Wait()
		}
		var frame []byte
		if len(c.ctrl) > 0 {
			frame = c.ctrl[0]
			c.ctrl[0] = nil
			c.ctrl = c.ctrl[1:]
		} else if c.closing || c.qclosed {
			c.qmu.Unlock()
			if c.closing {
				// Graceful abort after ERROR: send TLS close_notify and let the
				// reader observe the peer's EOF (or a short deadline) so the
				// socket is not reset while the peer may still be reading the
				// queued ERROR frame. cleanup closes the socket afterwards.
				_ = c.tls.CloseWrite()
				_ = c.tls.SetReadDeadline(time.Now().Add(errorFlushTimeout))
			} else {
				_ = c.tls.Close()
			}
			return
		} else {
			frame = c.mediaRing[c.mediaHead]
			c.mediaRing[c.mediaHead] = nil
			c.mediaHead = (c.mediaHead + 1) % c.mediaCap
			c.mediaCount--
		}
		closing := c.closing
		closingAt := c.closingAt
		c.qmu.Unlock()

		timeout := writeTimeout
		if closing {
			remaining := errorFlushTimeout - time.Since(closingAt)
			if remaining <= 0 {
				c.qmu.Lock()
				c.qclosed = true
				c.qcond.Broadcast()
				c.qmu.Unlock()
				_ = c.tls.Close()
				return
			}
			if remaining < timeout {
				timeout = remaining
			}
		}
		_ = c.tls.SetWriteDeadline(time.Now().Add(timeout))
		if _, err := c.tls.Write(frame); err != nil {
			c.srv.log.Debug("write failed", "session", c.sessionID, "err", err)
			_ = c.tls.Close()
			c.qmu.Lock()
			c.qclosed = true
			c.qcond.Broadcast()
			c.qmu.Unlock()
			return
		}
	}
}

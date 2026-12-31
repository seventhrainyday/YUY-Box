package libbox

import (
	"context"
	"errors"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing/service"
)

// A transport failure has neither an HTTP response nor a delay. Command
// errors are returned separately so a stopped service cannot fail a node.
type HealthResponse struct {
	Status int32
	Delay  int32
}

func (s *CommandServer) ProbeHealth(tag, link string, timeoutMillis int32) (*HealthResponse, error) {
	instance := s.Instance()
	if instance == nil || instance.Box() == nil || tag == "" || timeoutMillis <= 0 {
		return nil, errors.New("invalid health session")
	}
	outbound, loaded := instance.Box().Outbound().Outbound(tag)
	if !loaded {
		return nil, errors.New("missing health outbound")
	}
	if _, group := outbound.(adapter.OutboundGroup); group {
		return nil, errors.New("expected a single health outbound")
	}
	ctx, cancel := context.WithTimeout(instance.Context(), time.Duration(timeoutMillis)*time.Millisecond)
	defer cancel()
	delay, code, err := urltest.URLTestWithStatus(ctx, link, outbound)
	if s.Instance() != instance || instance.Context().Err() != nil {
		return nil, errors.New("health session changed")
	}
	history := service.PtrFromContext[urltest.HistoryStorage](instance.Context())
	if err != nil {
		history.DeleteURLTestHistory(tag)
		return &HealthResponse{}, nil
	}
	result := &HealthResponse{Status: int32(code)}
	if code >= 200 && code < 400 {
		delay = max(delay, 1)
		history.StoreURLTestHistory(tag, &adapter.URLTestHistory{Time: time.Now(), Delay: delay})
		result.Delay = int32(delay)
	}
	return result, nil
}

package tunnel

import "sync"

// delayTestEarlyOrder writes the score order captured at the start of a group
// delay test as soon as a higher-ranked member passes. It does not pin a node.
// The same rule is the desktop delay-test early picker.
type delayTestEarlyOrder struct {
	mu         sync.Mutex
	ordered    []string
	rankByName map[string]int
	passed     map[string]struct{}
	best       string
	bestRank   int
	timeoutMs  int
	apply      func([]string)
	stopped    bool
}

func newDelayTestEarlyOrder(ordered []string, timeoutMs int, apply func([]string)) *delayTestEarlyOrder {
	copied := make([]string, len(ordered))
	copy(copied, ordered)
	ranks := make(map[string]int, len(copied))
	for idx, name := range copied {
		if _, exists := ranks[name]; !exists {
			ranks[name] = idx
		}
	}
	return &delayTestEarlyOrder{
		ordered:    copied,
		rankByName: ranks,
		passed:     make(map[string]struct{}, len(copied)),
		bestRank:   len(copied),
		timeoutMs:  timeoutMs,
		apply:      apply,
	}
}

func (e *delayTestEarlyOrder) onResult(name string, delay int) {
	if e == nil || e.apply == nil {
		return
	}
	if isSkipLeafProxyName(name) || delay <= 0 || delay >= e.timeoutMs {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.stopped {
		return
	}
	if e.best == "" {
		e.bestRank = len(e.ordered)
	}
	e.passed[name] = struct{}{}
	rank, ok := e.rankByName[name]
	if !ok || rank >= e.bestRank {
		return
	}
	e.bestRank = rank
	e.best = name
	e.apply(e.ordered)
}

func (e *delayTestEarlyOrder) stop() {
	if e == nil {
		return
	}
	e.mu.Lock()
	e.stopped = true
	e.mu.Unlock()
}

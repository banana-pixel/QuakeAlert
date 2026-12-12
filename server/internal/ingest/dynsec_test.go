// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package ingest

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"
)

type fakeDynSecTransport struct {
	mu       sync.Mutex
	cb       MessageHandler
	commands []map[string]any
	errFor   map[string]string
}

func (f *fakeDynSecTransport) Subscribe(topic string, _ byte, cb MessageHandler) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if topic == dynSecResponseTopic {
		f.cb = cb
	}
	return nil
}

func (f *fakeDynSecTransport) IsConnected() bool { return true }
func (f *fakeDynSecTransport) Disconnect(uint)   {}
func (f *fakeDynSecTransport) Publish(topic string, _ byte, payload []byte) error {
	if topic != dynSecCommandTopic {
		return nil
	}
	var env dynSecEnvelope
	if err := json.Unmarshal(payload, &env); err != nil {
		return err
	}
	f.mu.Lock()
	cb := f.cb
	var resps []dynSecRespItem
	for _, c := range env.Commands {
		f.commands = append(f.commands, c)
		name, _ := c["command"].(string)
		corr, _ := c["correlationData"].(string)
		resps = append(resps, dynSecRespItem{
			Command:         name,
			CorrelationData: corr,
			Error:           f.errFor[name],
		})
	}
	f.mu.Unlock()

	if cb != nil {
		out, _ := json.Marshal(dynSecRespEnvelope{Responses: resps})
		go cb(staticMessage{topic: dynSecResponseTopic, payload: out})
	}
	return nil
}

type staticMessage struct {
	topic   string
	payload []byte
}

func (m staticMessage) Topic() string   { return m.topic }
func (m staticMessage) Payload() []byte { return m.payload }

func TestDynSecProvisionDisableDelete(t *testing.T) {
	tr := &fakeDynSecTransport{errFor: map[string]string{}}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	ds := NewDynSecClient(tr, log)
	if err := ds.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	if err := ds.ProvisionNode(ctx, "NODE-1234ABCD", "super-secret-pass"); err != nil {
		t.Fatalf("ProvisionNode: %v", err)
	}
	if err := ds.DisableNode(ctx, "NODE-1234ABCD"); err != nil {
		t.Fatalf("DisableNode: %v", err)
	}
	if err := ds.EnableNode(ctx, "NODE-1234ABCD"); err != nil {
		t.Fatalf("EnableNode: %v", err)
	}
	if err := ds.DeleteNode(ctx, "NODE-1234ABCD"); err != nil {
		t.Fatalf("DeleteNode: %v", err)
	}

	tr.mu.Lock()
	defer tr.mu.Unlock()
	if len(tr.commands) != 6 {
		t.Fatalf("expected 6 dynsec commands, got %d", len(tr.commands))
	}
	if tr.commands[0]["command"] != "createRole" || tr.commands[0]["rolename"] != "node-NODE-1234ABCD" {
		t.Fatalf("unexpected first command: %+v", tr.commands[0])
	}
	if tr.commands[1]["command"] != "createClient" || tr.commands[1]["username"] != "NODE-1234ABCD" {
		t.Fatalf("unexpected second command: %+v", tr.commands[1])
	}
}

func TestDynSecDisableIgnoresNotFound(t *testing.T) {
	tr := &fakeDynSecTransport{errFor: map[string]string{"disableClient": "Client not found"}}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	ds := NewDynSecClient(tr, log)
	if err := ds.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if err := ds.DisableNode(context.Background(), "NODE-LEGACY01"); err != nil {
		t.Fatalf("expected nil on legacy client not found, got %v", err)
	}
}

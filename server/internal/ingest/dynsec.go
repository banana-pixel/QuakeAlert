// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package ingest

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"time"
)

const (
	dynSecCommandTopic  = "$CONTROL/dynamic-security/v1"
	dynSecResponseTopic = "$CONTROL/dynamic-security/v1/response"
	dynSecDefaultTO     = 3 * time.Second
)

// DynSecTransport adalah gabungan Client+Publisher yang dipenuhi *gomqttClient.
type DynSecTransport interface {
	Client
	Publisher
}

// DynSecClient mengelola kredensial & ACL per-node melalui Mosquitto Dynamic
// Security Plugin ($CONTROL/dynamic-security/v1). Setiap node baru mendapat
// username = station_id, password unik, dan role literal sensor/<id>/* sehingga
// satu node dapat dicabut tanpa memengaruhi node lain.
type DynSecClient struct {
	transport DynSecTransport
	log       *slog.Logger

	mu      sync.Mutex
	pending map[string]chan dynSecRespItem
}

type dynSecEnvelope struct {
	Commands []map[string]any `json:"commands"`
}

type dynSecRespEnvelope struct {
	Responses []dynSecRespItem `json:"responses"`
}

type dynSecRespItem struct {
	Command         string `json:"command"`
	CorrelationData string `json:"correlationData"`
	Error           string `json:"error"`
}

// NewDynSecClient membuat pengelola kredensial broker berbasis DynSec.
// Panggil Start() sebelum memproses request provisioning.
func NewDynSecClient(transport DynSecTransport, log *slog.Logger) *DynSecClient {
	return &DynSecClient{
		transport: transport,
		log:       log,
		pending:   make(map[string]chan dynSecRespItem),
	}
}

// Start melanggan topik respons $CONTROL/dynamic-security/v1/response.
func (d *DynSecClient) Start() error {
	return d.transport.Subscribe(dynSecResponseTopic, 1, d.handleResponse)
}

func (d *DynSecClient) handleResponse(msg Message) {
	var env dynSecRespEnvelope
	if err := json.Unmarshal(msg.Payload(), &env); err != nil {
		d.log.Warn("dynsec: gagal parse respons", "err", err)
		return
	}
	for _, item := range env.Responses {
		if item.CorrelationData == "" {
			continue
		}
		d.mu.Lock()
		ch, ok := d.pending[item.CorrelationData]
		if ok {
			delete(d.pending, item.CorrelationData)
		}
		d.mu.Unlock()
		if ok {
			select {
			case ch <- item:
			default:
			}
		}
	}
}

func (d *DynSecClient) execCommand(ctx context.Context, cmd map[string]any) error {
	corr, err := randomCorrelationID()
	if err != nil {
		return err
	}
	cmd["correlationData"] = corr

	ch := make(chan dynSecRespItem, 1)
	d.mu.Lock()
	d.pending[corr] = ch
	d.mu.Unlock()

	defer func() {
		d.mu.Lock()
		delete(d.pending, corr)
		d.mu.Unlock()
	}()

	payload, err := json.Marshal(dynSecEnvelope{Commands: []map[string]any{cmd}})
	if err != nil {
		return fmt.Errorf("dynsec: marshal command: %w", err)
	}
	if err := d.transport.Publish(dynSecCommandTopic, 1, payload); err != nil {
		return fmt.Errorf("dynsec: publish command: %w", err)
	}

	waitCtx := ctx
	if _, hasDeadline := ctx.Deadline(); !hasDeadline {
		var cancel context.CancelFunc
		waitCtx, cancel = context.WithTimeout(ctx, dynSecDefaultTO)
		defer cancel()
	}

	select {
	case resp := <-ch:
		if resp.Error != "" {
			return fmt.Errorf("dynsec %s: %s", resp.Command, resp.Error)
		}
		return nil
	case <-waitCtx.Done():
		return fmt.Errorf("dynsec: timeout menunggu respons broker: %w", waitCtx.Err())
	}
}

func nodeRoleName(stationID string) string {
	return "node-" + stationID
}

// ProvisionNode membuat role ACL literal khusus untuk stationID lalu membuat
// client MQTT dengan username = stationID dan password unik.
func (d *DynSecClient) ProvisionNode(ctx context.Context, stationID, password string) error {
	role := nodeRoleName(stationID)
	acls := []map[string]any{
		{"acltype": "publishClientSend", "topic": "sensor/" + stationID + "/trigger", "allow": true},
		{"acltype": "publishClientSend", "topic": "sensor/" + stationID + "/heartbeat", "allow": true},
		{"acltype": "publishClientSend", "topic": "sensor/" + stationID + "/status", "allow": true},
		{"acltype": "subscribeLiteral", "topic": "sensor/" + stationID + "/command", "allow": true},
	}

	err := d.execCommand(ctx, map[string]any{
		"command":  "createRole",
		"rolename": role,
		"acls":     acls,
	})
	if err != nil && !strings.Contains(strings.ToLower(err.Error()), "already exists") {
		return err
	}

	return d.execCommand(ctx, map[string]any{
		"command":  "createClient",
		"username": stationID,
		"password": password,
		"roles": []map[string]any{
			{"rolename": role, "priority": 1},
		},
	})
}

// DisableNode menonaktifkan akses broker node saat operator mencabut verifikasi.
func (d *DynSecClient) DisableNode(ctx context.Context, stationID string) error {
	err := d.execCommand(ctx, map[string]any{
		"command":  "disableClient",
		"username": stationID,
	})
	if err != nil && strings.Contains(strings.ToLower(err.Error()), "not found") {
		return nil
	}
	return err
}

// EnableNode mengaktifkan kembali akses broker node bila operator memverifikasi ulang.
func (d *DynSecClient) EnableNode(ctx context.Context, stationID string) error {
	err := d.execCommand(ctx, map[string]any{
		"command":  "enableClient",
		"username": stationID,
	})
	if err != nil && strings.Contains(strings.ToLower(err.Error()), "not found") {
		return nil
	}
	return err
}

// DeleteNode menghapus client dan role node saat registrasi pending dibatalkan.
func (d *DynSecClient) DeleteNode(ctx context.Context, stationID string) error {
	err := d.execCommand(ctx, map[string]any{
		"command":  "deleteClient",
		"username": stationID,
	})
	if err != nil && !strings.Contains(strings.ToLower(err.Error()), "not found") {
		return err
	}
	roleErr := d.execCommand(ctx, map[string]any{
		"command":  "deleteRole",
		"rolename": nodeRoleName(stationID),
	})
	if roleErr != nil && !strings.Contains(strings.ToLower(roleErr.Error()), "not found") {
		return roleErr
	}
	return nil
}

// SendNodeCommand mengirim perintah operasional (mis. "ota", "ping", "reboot")
// ke topik sensor/<stationID>/command.
func (d *DynSecClient) SendNodeCommand(stationID, command string) error {
	return d.transport.Publish("sensor/"+stationID+"/command", 1, []byte(command))
}

func randomCorrelationID() (string, error) {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}

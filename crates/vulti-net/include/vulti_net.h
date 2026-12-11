// vulti-net: the "any network" transport on iroh (crates/vulti-net/src/ffi.rs
// has each call's rules). Every call blocks its thread.
#ifndef VULTI_NET_H
#define VULTI_NET_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

typedef struct vn_node vn_node;
typedef struct vn_conn vn_conn;
typedef struct vn_cancel_token vn_cancel_token;

#define VN_KIND_QR 0
#define VN_KIND_SYNC 1

void vn_key_generate(uint8_t *out32);

vn_node *vn_node_start(const uint8_t *key32, bool relay_only);
char *vn_node_address(const vn_node *node, uint32_t wait_ms);
vn_conn *vn_node_dial(const vn_node *node, const char *address, uint8_t kind, uint32_t wait_ms,
                      const vn_cancel_token *cancel);
vn_conn *vn_node_accept(const vn_node *node, uint8_t kind, uint32_t wait_ms);
void vn_node_network_changed(const vn_node *node);
void vn_node_close(const vn_node *node);
bool vn_node_is_closed(const vn_node *node);
void vn_node_free(vn_node *node);

ssize_t vn_conn_read(const vn_conn *conn, uint8_t *buf, size_t len, uint32_t wait_ms);
bool vn_conn_write(const vn_conn *conn, const uint8_t *data, size_t len);
void vn_conn_close_write(const vn_conn *conn);
void vn_conn_close(const vn_conn *conn);
bool vn_conn_is_direct(const vn_conn *conn);
void vn_conn_free(vn_conn *conn);

vn_cancel_token *vn_cancel_new(void);
void vn_cancel(const vn_cancel_token *cancel);
void vn_cancel_free(vn_cancel_token *cancel);

char *vn_last_error(void);
void vn_string_free(char *s);

#endif

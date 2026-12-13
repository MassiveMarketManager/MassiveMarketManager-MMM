ui = true
storage "raft" {
  path    = "/vault/file"
  node_id = "vault-1"
}

listener "tcp" {
  address     = "0.0.0.0:8200"
  tls_disable = 1        # для локального/тестового prod без TLS
}

api_addr     = "http://vault:8200"
cluster_addr = "http://vault:8201"
disable_mlock = true     # required for raft storage since Vault 1.20; the container has no IPC_LOCK

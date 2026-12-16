package com.nexus.chat.service.terminal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** References only: credential values are resolved from the process environment, never returned. */
@Configuration
@ConfigurationProperties(prefix = "nexus.terminal")
public class TerminalConnectorProperties {
    private boolean enabled;
    private Map<String, HostBinding> hosts = new LinkedHashMap<>();
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Map<String, HostBinding> getHosts() { return hosts; }
    public void setHosts(Map<String, HostBinding> hosts) { this.hosts = hosts == null ? new LinkedHashMap<>() : hosts; }

    public static class HostBinding {
        private Long ownerUserId;
        private String credentialEnv;
        private boolean codexControlEnabled;
        private String codexProtocolCommit;
        private List<String> codexUserAgents = List.of();
        public boolean isCodexControlEnabled() { return codexControlEnabled; }
        public void setCodexControlEnabled(boolean value) { codexControlEnabled = value; }
        public String getCodexProtocolCommit() { return codexProtocolCommit; }
        public void setCodexProtocolCommit(String value) { codexProtocolCommit = value; }
        public List<String> getCodexUserAgents() { return codexUserAgents; }
        public void setCodexUserAgents(List<String> values) { codexUserAgents = values == null ? List.of() : List.copyOf(values); }
        public Long getOwnerUserId() { return ownerUserId; }
        public void setOwnerUserId(Long ownerUserId) { this.ownerUserId = ownerUserId; }
        public String getCredentialEnv() { return credentialEnv; }
        public void setCredentialEnv(String credentialEnv) { this.credentialEnv = credentialEnv; }
    }
}

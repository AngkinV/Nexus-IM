package com.nexus.chat.controller.terminal;

import com.nexus.chat.dto.agent.AgentCommonResponse;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.terminal.TerminalAgentService;
import com.nexus.chat.service.terminal.TerminalDtos.*;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class TerminalAgentController {
    private final TerminalAgentService terminal;
    private final JwtTokenProvider jwt;

    @GetMapping("/api/terminal/hosts")
    public ResponseEntity<?> hosts(HttpServletRequest request) {
        return ok(request, Map.of("hosts", terminal.hosts(user(request))));
    }
    @PostMapping("/api/terminal/hosts")
    public ResponseEntity<?> register(@RequestBody RegisterHost body, HttpServletRequest request) {
        return ok(request, terminal.register(user(request), body));
    }
    @PostMapping("/api/terminal/hosts/{hostId}/revoke")
    public ResponseEntity<?> revoke(@PathVariable String hostId, HttpServletRequest request) {
        return ok(request, terminal.revoke(user(request), hostId));
    }
    @GetMapping("/api/terminal/targets")
    public ResponseEntity<?> targets(HttpServletRequest request) {
        return ok(request, Map.of("targets", terminal.targets(user(request))));
    }
    @GetMapping("/api/terminal/targets/{targetId}")
    public ResponseEntity<?> target(@PathVariable String targetId, HttpServletRequest request) {
        return ok(request, terminal.target(user(request), targetId));
    }
    @GetMapping("/api/terminal/targets/{targetId}/events")
    public ResponseEntity<?> events(@PathVariable String targetId, @RequestParam String hostEpoch,
            @RequestParam String instanceId, @RequestParam long targetGeneration,
            @RequestParam(defaultValue = "") String cursor, @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request) {
        return ok(request, terminal.events(user(request), targetId, hostEpoch, instanceId, targetGeneration, cursor, limit));
    }
    @PostMapping("/api/terminal/targets/{targetId}/grant")
    public ResponseEntity<?> grant(@PathVariable String targetId, @RequestBody GrantRequest body, HttpServletRequest request) {
        return ok(request, terminal.grant(user(request), targetId, body));
    }
    @DeleteMapping("/api/terminal/targets/{targetId}/grant")
    public ResponseEntity<?> revokeGrant(@PathVariable String targetId, HttpServletRequest request) {
        terminal.revokeGrant(user(request), targetId); return ok(request, Map.of("revoked", true));
    }
    @PostMapping("/api/terminal/targets/{targetId}/commands")
    public ResponseEntity<?> command(@PathVariable String targetId, @RequestBody CommandRequest body, HttpServletRequest request) {
        return ok(request, terminal.command(user(request), targetId, body));
    }
    @GetMapping("/api/terminal/targets/{targetId}/commands")
    public ResponseEntity<?> receipts(@PathVariable String targetId, HttpServletRequest request) {
        return ok(request, Map.of("receipts", terminal.receipts(user(request), targetId)));
    }

    @PostMapping("/api/terminal-connector/connect")
    public ResponseEntity<?> connect(@RequestHeader(value = "Authorization", required = false) String authorization,
                                     @RequestBody Connect body) {
        return ResponseEntity.ok(Map.of("host", terminal.connect(authorization, body)));
    }
    @PostMapping("/api/terminal-connector/exchange")
    public ResponseEntity<?> exchange(@RequestHeader(value = "Authorization", required = false) String authorization,
                                      @RequestBody Exchange body) {
        return ResponseEntity.ok(terminal.exchange(authorization, body));
    }
    @PostMapping("/api/terminal-connector/claim")
    public ResponseEntity<?> claim(@RequestHeader(value = "Authorization", required = false) String authorization,
                                   @RequestBody Claim body) {
        return ResponseEntity.ok(terminal.claim(authorization, body));
    }

    private Long user(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED);
        return jwt.getUserIdFromToken(header.substring(7));
    }
    private ResponseEntity<?> ok(HttpServletRequest request, Object data) {
        Object requestId = request.getAttribute("requestId");
        String id = requestId instanceof String text && !text.isBlank() ? text : "req_" + UUID.randomUUID().toString().replace("-", "");
        return ResponseEntity.ok(AgentCommonResponse.ok(id, data));
    }
}

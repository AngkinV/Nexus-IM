package com.nexus.chat.controller.localagent;

import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.SetupResponse;
import com.nexus.chat.service.localagent.LocalAgentDiscoveryService;
import com.nexus.chat.service.localagent.LocalDiscoveryAccessService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@Profile("!public & !funnel")
@RequestMapping("/api/local-agent-discovery")
public class LocalAgentDiscoveryController {
    private final LocalAgentDiscoveryService discoveryService;
    private final LocalDiscoveryAccessService access;
    public LocalAgentDiscoveryController(LocalAgentDiscoveryService discoveryService, LocalDiscoveryAccessService access) {
        this.discoveryService = discoveryService; this.access = access;
    }

    /** Metadata-free bootstrap. A JWT alone can neither authorize nor enumerate the OS. */
    @GetMapping("/setup")
    public ResponseEntity<SetupResponse> setup(Authentication authentication, HttpServletRequest request) {
        return noStore(access.setup(authentication, request));
    }
    @PostMapping("/authorization")
    public ResponseEntity<SetupResponse> authorize(Authentication authentication, HttpServletRequest request, @RequestBody String body) {
        return noStore(access.authorize(authentication, request, body));
    }
    @PostMapping("/authorization/revoke")
    public ResponseEntity<SetupResponse> revoke(Authentication authentication, HttpServletRequest request, @RequestBody String body) {
        return noStore(access.revoke(authentication, request, body));
    }
    @GetMapping("/processes")
    public ResponseEntity<DiscoveryResponse> processes(Authentication authentication, HttpServletRequest request) {
        String epoch = access.requireAuthorization(authentication, request);
        DiscoveryResponse result = discoveryService.discoverAuthorized(epoch);
        access.requireCurrentEpoch(authentication, request, epoch);
        return noStore(result);
    }
    @PostMapping("/processes")
    public ResponseEntity<DiscoveryResponse> selectedProcesses(Authentication authentication, HttpServletRequest request,
                                                               @RequestBody String body) {
        String epoch = access.requireAuthorization(authentication, request, body);
        DiscoveryResponse result = discoveryService.discoverAuthorized(epoch, access.readObservationProducts(body));
        access.requireCurrentEpoch(authentication, request, epoch);
        return noStore(result);
    }
    @ExceptionHandler(LocalDiscoveryAccessService.Denied.class)
    public ResponseEntity<Map<String, String>> denied(LocalDiscoveryAccessService.Denied error) {
        return ResponseEntity.status(error.status).cacheControl(CacheControl.noStore())
                .body(Map.of("status", error.status == 401 ? "unauthorized" : "forbidden", "message", error.getMessage()));
    }
    private static <T> ResponseEntity<T> noStore(T body) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body); }
}

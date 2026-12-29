package reader.server.identitysync;

import java.security.Principal;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class IdentitySyncController {
    private final IdentityService identities;
    private final SyncService sync;

    public IdentitySyncController(IdentityService identities, SyncService sync) {
        this.identities = identities;
        this.sync = sync;
    }

    @PostMapping("/session/login")
    public SyncContract.Tokens login(@RequestBody SyncContract.Login request) {
        return identities.login(request);
    }

    @PostMapping("/session/refresh")
    public SyncContract.Tokens refresh(@RequestBody SyncContract.Refresh request) {
        return identities.refresh(request);
    }

    @GetMapping("/session/current")
    public SyncContract.CurrentSession current(@RequestHeader("Authorization") String authorization) {
        return identities.current(authorization.substring(7));
    }

    @PostMapping("/session/revoke-device")
    public java.util.Map<String, Long> revoke(@RequestBody SyncContract.Revoke request,
            @RequestHeader("Idempotency-Key") String key, Principal principal) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{8,128}") || request == null) IdentityService.invalid();
        return java.util.Map.of("revocationRevision", identities.revoke(UUID.fromString(principal.getName()), request.targetDeviceId(), key));
    }

    @PostMapping("/sync/push")
    public SyncContract.PushResult push(@RequestBody SyncContract.Push request,
            @RequestHeader("Idempotency-Key") String key, @RequestHeader("Authorization") String authorization,
            Principal principal) {
        String bearer = authorization.substring(7);
        return sync.push(UUID.fromString(principal.getName()), identities.sessionId(bearer),
                identities.deviceId(bearer), key, request);
    }

    @GetMapping("/sync/pull")
    public SyncContract.ChangeBatch pull(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "100") int limit, @RequestHeader("Authorization") String authorization,
            Principal principal) {
        return sync.pull(UUID.fromString(principal.getName()), identities.sessionId(authorization.substring(7)), cursor, limit);
    }
}

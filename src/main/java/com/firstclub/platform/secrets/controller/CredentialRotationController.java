package com.firstclub.platform.secrets.controller;

import com.firstclub.platform.secrets.entity.CredentialVersion;
import com.firstclub.platform.secrets.service.CredentialRotationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Internal admin API for credential rotation.
 *
 * <table>
 *   <tr><th>Method</th><th>Path</th><th>Description</th></tr>
 *   <tr><td>GET</td>  <td>/internal/credentials/{name}/versions</td> <td>List all versions</td></tr>
 *   <tr><td>GET</td>  <td>/internal/credentials/{name}/active</td>   <td>Current active version</td></tr>
 *   <tr><td>POST</td> <td>/internal/credentials/{name}/prepare</td>  <td>Stage a NEXT version</td></tr>
 *   <tr><td>POST</td> <td>/internal/credentials/{name}/promote</td>  <td>Promote NEXT → ACTIVE</td></tr>
 * </table>
 */
@RestController
@RequestMapping("/internal/credentials")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
@Tag(name = "Credential Rotation — Internal", description = "Dual-key credential rotation management")
public class CredentialRotationController {

    private final CredentialRotationService rotationService;

    @GetMapping("/{name}/versions")
    @Operation(summary = "List all versions for a credential")
    public ResponseEntity<List<CredentialVersion>> listVersions(@PathVariable String name) {
        return ResponseEntity.ok(rotationService.listVersions(name));
    }

    @GetMapping("/{name}/active")
    @Operation(summary = "Get the current active version for a credential")
    public ResponseEntity<CredentialVersion> getActive(@PathVariable String name) {
        return rotationService.currentActive(name)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{name}/prepare")
    @Operation(summary = "Stage a new NEXT credential version",
               description = "Key material and optional notes in request body.")
    public ResponseEntity<CredentialVersion> prepare(
            @PathVariable String name,
            @RequestBody PrepareRequest request) {
        return ResponseEntity.ok(rotationService.prepare(name, request.keyMaterial(), request.notes()));
    }

    @PostMapping("/{name}/promote")
    @Operation(summary = "Promote NEXT to ACTIVE, retiring the current ACTIVE version")
    public ResponseEntity<CredentialVersion> promote(@PathVariable String name) {
        return ResponseEntity.ok(rotationService.promote(name));
    }

    public record PrepareRequest(String keyMaterial, String notes) {}
}

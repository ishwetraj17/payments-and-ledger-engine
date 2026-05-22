package com.firstclub.platform.secrets.service;

import com.firstclub.platform.secrets.entity.CredentialVersion;

import java.util.List;

/**
 * Manages dual-key credential rotation.
 *
 * <h3>Typical workflow</h3>
 * <ol>
 *   <li>Call {@link #prepare} with the new key material — creates a NEXT version.</li>
 *   <li>Deploy consumers that can verify with both ACTIVE and NEXT keys.</li>
 *   <li>Call {@link #promote} — atomically retires ACTIVE, activates NEXT.</li>
 *   <li>Remove support for the old key from consumers after the overlap window.</li>
 * </ol>
 */
public interface CredentialRotationService {

    /**
     * Stores a new NEXT version for the named credential.
     *
     * @param credentialName logical credential name (e.g. "webhook.secret")
     * @param keyMaterial    new key material
     * @param notes          optional operator notes
     * @return the newly created NEXT version
     * @throws IllegalStateException if a NEXT version already exists for this credential
     */
    CredentialVersion prepare(String credentialName, String keyMaterial, String notes);

    /**
     * Promotes the NEXT version to ACTIVE, retiring the current ACTIVE version.
     *
     * <p>If there is no existing ACTIVE, the NEXT simply becomes ACTIVE with no retirement.
     *
     * @param credentialName logical credential name
     * @return the newly promoted (now ACTIVE) version
     * @throws IllegalStateException if no NEXT version exists
     */
    CredentialVersion promote(String credentialName);

    /**
     * Returns the current ACTIVE version for the named credential, if one exists.
     */
    java.util.Optional<CredentialVersion> currentActive(String credentialName);

    /**
     * Returns all versions for the named credential, newest first.
     */
    List<CredentialVersion> listVersions(String credentialName);
}

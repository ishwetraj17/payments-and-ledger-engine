package com.firstclub.platform.secrets.service.impl;

import com.firstclub.platform.secrets.entity.CredentialVersion;
import com.firstclub.platform.secrets.entity.CredentialVersion.CredentialStatus;
import com.firstclub.platform.secrets.repository.CredentialVersionRepository;
import com.firstclub.platform.secrets.service.CredentialRotationService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class CredentialRotationServiceImpl implements CredentialRotationService {

    static final String METRIC_PREPARE = "secrets.rotation.prepare.total";
    static final String METRIC_PROMOTE = "secrets.rotation.promote.total";

    private final CredentialVersionRepository repository;
    private final MeterRegistry               meterRegistry;

    private Counter prepareCounter;
    private Counter promoteCounter;

    @PostConstruct
    void init() {
        prepareCounter = meterRegistry.counter(METRIC_PREPARE);
        promoteCounter = meterRegistry.counter(METRIC_PROMOTE);
    }

    @Override
    @Transactional
    public CredentialVersion prepare(String credentialName, String keyMaterial, String notes) {
        if (repository.existsByCredentialNameAndStatus(credentialName, CredentialStatus.NEXT)) {
            throw new IllegalStateException(
                    "A NEXT version already exists for credential '" + credentialName
                    + "'. Promote or discard it before preparing a new one.");
        }

        int nextVersion = repository.findMaxVersionByName(credentialName) + 1;
        CredentialVersion version = CredentialVersion.builder()
                .credentialName(credentialName)
                .version(nextVersion)
                .keyMaterial(keyMaterial)
                .status(CredentialStatus.NEXT)
                .notes(notes)
                .build();

        CredentialVersion saved = repository.save(version);
        prepareCounter.increment();
        log.info("Credential rotation: prepared NEXT v{} for '{}'", nextVersion, credentialName);
        return saved;
    }

    @Override
    @Transactional
    public CredentialVersion promote(String credentialName) {
        CredentialVersion next = repository
                .findByCredentialNameAndStatus(credentialName, CredentialStatus.NEXT)
                .orElseThrow(() -> new IllegalStateException(
                        "No NEXT version found for credential '" + credentialName + "'. Call prepare() first."));

        // Retire the current ACTIVE version, if any
        repository.findByCredentialNameAndStatus(credentialName, CredentialStatus.ACTIVE)
                .ifPresent(active -> {
                    active.setStatus(CredentialStatus.RETIRED);
                    active.setRetiredAt(LocalDateTime.now());
                    repository.save(active);
                    log.info("Credential rotation: retired ACTIVE v{} for '{}'", active.getVersion(), credentialName);
                });

        next.setStatus(CredentialStatus.ACTIVE);
        next.setActivatedAt(LocalDateTime.now());
        CredentialVersion promoted = repository.save(next);
        promoteCounter.increment();
        log.info("Credential rotation: promoted v{} to ACTIVE for '{}'", promoted.getVersion(), credentialName);
        return promoted;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<CredentialVersion> currentActive(String credentialName) {
        return repository.findByCredentialNameAndStatus(credentialName, CredentialStatus.ACTIVE);
    }

    @Override
    @Transactional(readOnly = true)
    public List<CredentialVersion> listVersions(String credentialName) {
        return repository.findByCredentialNameOrderByVersionDesc(credentialName);
    }
}

package com.firstclub.platform.secrets.repository;

import com.firstclub.platform.secrets.entity.CredentialVersion;
import com.firstclub.platform.secrets.entity.CredentialVersion.CredentialStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface CredentialVersionRepository extends JpaRepository<CredentialVersion, Long> {

    Optional<CredentialVersion> findByCredentialNameAndStatus(String credentialName, CredentialStatus status);

    List<CredentialVersion> findByCredentialNameOrderByVersionDesc(String credentialName);

    /** Max version for a given credential name; used to auto-increment when preparing next. */
    @Query("SELECT COALESCE(MAX(cv.version), 0) FROM CredentialVersion cv WHERE cv.credentialName = :name")
    int findMaxVersionByName(@Param("name") String name);

    boolean existsByCredentialNameAndStatus(String credentialName, CredentialStatus status);
}

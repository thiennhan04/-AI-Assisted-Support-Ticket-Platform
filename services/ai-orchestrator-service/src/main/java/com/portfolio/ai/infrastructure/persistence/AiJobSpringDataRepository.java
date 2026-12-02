package com.portfolio.ai.infrastructure.persistence;

import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobType;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AiJobSpringDataRepository extends JpaRepository<AiJob, UUID> {
    Optional<AiJob> findByTenantIdAndId(UUID tenantId, UUID id);

    Optional<AiJob> findByTenantIdAndJobTypeAndSubjectIdAndInputHash(
            UUID tenantId, AiJobType jobType, UUID subjectId, String inputHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from AiJob j where j.tenantId = :tenantId and j.id = :id")
    Optional<AiJob> findForUpdate(@Param("tenantId") UUID tenantId, @Param("id") UUID id);
}

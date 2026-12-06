package com.portfolio.ticket.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface TicketSpringDataRepository
        extends JpaRepository<TicketJpaEntity, UUID>, JpaSpecificationExecutor<TicketJpaEntity> {

    @Query(value = "SELECT nextval('ticket.ticket_number_seq')", nativeQuery = true)
    long nextNumberSequenceValue();

    Optional<TicketJpaEntity> findByTenantIdAndId(UUID tenantId, UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TicketJpaEntity t where t.tenantId = :tenantId and t.id = :id")
    Optional<TicketJpaEntity> findForUpdate(UUID tenantId, UUID id);
}

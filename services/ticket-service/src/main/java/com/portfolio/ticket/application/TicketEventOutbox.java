package com.portfolio.ticket.application;

import com.portfolio.ticket.domain.Ticket;
import com.portfolio.ticket.domain.TicketAnalysisRequest;

public interface TicketEventOutbox {

    void appendTicketCreated(Ticket ticket);

    void appendAnalysisRequested(Ticket ticket, TicketAnalysisRequest request);
}

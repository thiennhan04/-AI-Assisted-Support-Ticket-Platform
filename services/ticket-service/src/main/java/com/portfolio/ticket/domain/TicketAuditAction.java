package com.portfolio.ticket.domain;

public enum TicketAuditAction {
    TICKET_CREATED,
    CONTENT_UPDATED,
    PRIORITY_CHANGED,
    CATEGORY_CHANGED,
    ASSIGNEE_CHANGED,
    STATUS_CHANGED,
    COMMENT_ADDED,
    AI_ANALYSIS_RECEIVED
}

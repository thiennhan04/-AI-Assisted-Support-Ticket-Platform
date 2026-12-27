package com.portfolio.ai.api;

import com.portfolio.ai.api.dto.AiJobResponse;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.application.AiJobService;
import com.portfolio.ai.application.AnalysisService;
import com.portfolio.ai.application.DraftReplyService;
import com.portfolio.ai.application.ServicePrincipal;
import com.portfolio.ai.domain.AiJobType;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/ai-jobs")
public class AiJobInternalController {
    private final AiJobService service;
    private final AnalysisService analysis;
    private final DraftReplyService drafts;

    public AiJobInternalController(
            AiJobService service, AnalysisService analysis, DraftReplyService drafts) {
        this.service = service;
        this.analysis = analysis;
        this.drafts = drafts;
    }

    @PostMapping("/{id}/execute")
    public ResponseEntity<AiJobResponse> execute(
            @AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        var caller = ServicePrincipal.from(token);
        var job = service.get(caller, id);
        if (job.getJobType() == AiJobType.DRAFT_REPLY) {
            job = drafts.execute(caller, id);
        } else {
            job = analysis.execute(caller, id);
        }
        var status = job.getStatus().isTerminal() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(AiJobResponse.from(job));
    }

    @PostMapping
    public ResponseEntity<AiJobResponse> create(
            @AuthenticationPrincipal Jwt token, @Valid @RequestBody CreateAiJobRequest request) {
        var caller = ServicePrincipal.from(token);
        var job = service.create(caller, request);
        var response = AiJobResponse.from(job);
        var status = job.getStatus().isTerminal() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        var location = URI.create("/internal/v1/ai-jobs/" + job.getId());
        return ResponseEntity.status(status)
                .location(location)
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @GetMapping("/{id}")
    public ResponseEntity<AiJobResponse> get(
            @AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        var caller = ServicePrincipal.from(token);
        var job = service.get(caller, id);
        var response = AiJobResponse.from(job);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}

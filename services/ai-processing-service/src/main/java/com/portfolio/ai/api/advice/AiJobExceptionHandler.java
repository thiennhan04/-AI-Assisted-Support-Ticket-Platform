package com.portfolio.ai.api.advice;

import com.portfolio.ai.domain.AiJobException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class AiJobExceptionHandler {
    @ExceptionHandler(AiJobException.class)
    ProblemDetail jobError(AiJobException exception, HttpServletRequest request) {
        return problem(exception.status(), exception.code(), exception.getMessage(), request);
    }

    @ExceptionHandler({
        MethodArgumentNotValidException.class,
        HttpMessageNotReadableException.class,
        MethodArgumentTypeMismatchException.class
    })
    ProblemDetail invalidRequest(Exception exception, HttpServletRequest request) {
        return problem(400, "INVALID_REQUEST", "Request fields or parameters are invalid", request);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail persistenceError(RuntimeException exception, HttpServletRequest request) {
        LoggerFactory.getLogger(AiJobExceptionHandler.class)
                .warn(
                        "event=ai_job_persistence_failed causeType={}",
                        exception.getClass().getSimpleName());
        return problem(
                503,
                "AI_JOB_PERSISTENCE_UNAVAILABLE",
                "Cannot access AI jobs; retry later",
                request);
    }

    private ProblemDetail problem(
            int status, String code, String detail, HttpServletRequest request) {
        var result = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(status), detail);
        result.setType(URI.create("urn:ticket-platform:error:" + code.toLowerCase(Locale.ROOT)));
        result.setInstance(URI.create(request.getRequestURI()));
        result.setProperty("code", code);
        result.setProperty("correlationId", UUID.randomUUID().toString());
        return result;
    }
}

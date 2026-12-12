package com.airtribe.payment.WalletLedger.controller;

import com.airtribe.payment.WalletLedger.dto.ApiErrorResponse;
import com.airtribe.payment.WalletLedger.filter.RequestIdFilter;
import com.airtribe.payment.WalletLedger.service.InsufficientFundsException;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiExceptionHandlerTests {
    @Test
    void insufficientFundsUsesSharedErrorShapeAndRequestId() throws Exception {
        ApiExceptionHandler handler = new ApiExceptionHandler();
        MockHttpServletRequest request = new MockHttpServletRequest();
        String requestId = UUID.randomUUID().toString();
        request.setAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE, requestId);

        var response = handler.handleInsufficientFunds(new InsufficientFundsException(), request);

        assertEquals(409, response.getStatusCode().value());
        ApiErrorResponse error = response.getBody();
        assertTrue(error != null);
        assertEquals("INSUFFICIENT_FUNDS", error.code());
        assertEquals("Source wallet has insufficient funds", error.message());
        assertEquals(requestId, error.request_id());
        var json = new ObjectMapper().readTree(new ObjectMapper().writeValueAsString(error));
        assertEquals("INSUFFICIENT_FUNDS", json.get("code").stringValue());
        assertEquals(requestId, json.get("request_id").stringValue());
        assertTrue(json.get("message").stringValue().contains("insufficient funds"));
    }

    @Test
    void requestIdFilterAddsRequestAttributeAndResponseHeader() throws Exception {
        RequestIdFilter filter = new RequestIdFilter();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (filteredRequest, filteredResponse) -> {
            assertTrue(filteredRequest.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE) instanceof String);
        };

        filter.doFilter(request, response, chain);

        String requestId = response.getHeader("X-Request-ID");
        assertTrue(requestId != null);
        assertEquals(requestId, request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE));
        UUID.fromString(requestId);
    }
}

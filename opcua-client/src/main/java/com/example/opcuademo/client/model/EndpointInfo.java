package com.example.opcuademo.client.model;

import java.util.List;

/** One EndpointDescription returned by the GetEndpoints service. */
public record EndpointInfo(
    String endpointUrl,
    String securityPolicy,
    String securityPolicyUri,
    String securityMode,
    int securityLevel,
    List<String> userTokenTypes,
    String transportProfileUri,
    String serverCertificateThumbprint) {}

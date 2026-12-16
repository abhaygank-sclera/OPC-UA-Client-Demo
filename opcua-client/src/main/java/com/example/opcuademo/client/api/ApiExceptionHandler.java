package com.example.opcuademo.client.api;

import com.example.opcuademo.client.connection.CertificateChangeNotAllowedException;
import com.example.opcuademo.client.connection.CertificateNotFoundException;
import com.example.opcuademo.client.connection.CertificatesUnavailableException;
import com.example.opcuademo.client.connection.EndpointChangeNotAllowedException;
import com.example.opcuademo.client.connection.NotConnectedException;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.device.DeviceNotFoundException;
import com.example.opcuademo.client.device.LiveSessionLimitException;
import com.example.opcuademo.client.device.LiveSessionNotFoundException;
import com.example.opcuademo.client.discovery.DiscoveryInProgressException;
import com.example.opcuademo.client.discovery.NodeNotFoundException;
import com.example.opcuademo.client.model.StatusCodeInfo;
import com.example.opcuademo.client.subscription.DataValueMapper;
import com.example.opcuademo.client.vdms.VdmsNotLinkedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Maps exceptions to {@link ApiError} bodies, including the OPC UA StatusCode where known. */
@RestControllerAdvice(basePackageClasses = ApiExceptionHandler.class)
public class ApiExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @ExceptionHandler({SensorNotFoundException.class, NodeNotFoundException.class, CertificateNotFoundException.class,
      DeviceNotFoundException.class, LiveSessionNotFoundException.class})
  ResponseEntity<ApiError> notFound(RuntimeException e, HttpServletRequest request) {
    return error(HttpStatus.NOT_FOUND, e.getMessage(), request, null);
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    MethodArgumentTypeMismatchException.class,
    MissingServletRequestParameterException.class,
    ConstraintViolationException.class,
    HandlerMethodValidationException.class
  })
  ResponseEntity<ApiError> badRequest(Exception e, HttpServletRequest request) {
    return error(HttpStatus.BAD_REQUEST, e.getMessage(), request, null);
  }

  @ExceptionHandler({EndpointChangeNotAllowedException.class, CertificateChangeNotAllowedException.class})
  ResponseEntity<ApiError> forbidden(RuntimeException e, HttpServletRequest request) {
    return error(HttpStatus.FORBIDDEN, e.getMessage(), request, null);
  }

  @ExceptionHandler({NotConnectedException.class, CertificatesUnavailableException.class, LiveSessionLimitException.class})
  ResponseEntity<ApiError> notConnected(RuntimeException e, HttpServletRequest request) {
    return error(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), request, null);
  }

  @ExceptionHandler({DiscoveryInProgressException.class, VdmsNotLinkedException.class})
  ResponseEntity<ApiError> conflict(RuntimeException e, HttpServletRequest request) {
    return error(HttpStatus.CONFLICT, e.getMessage(), request, null);
  }


  @ExceptionHandler(OpcUaServiceException.class)
  ResponseEntity<ApiError> opcUa(OpcUaServiceException e, HttpServletRequest request) {
    log.warn("{} {}: {}", request.getMethod(), request.getRequestURI(), e.getMessage());
    StatusCodeInfo status = e.getStatusCode().map(DataValueMapper::statusCodeInfo).orElse(null);
    return error(HttpStatus.BAD_GATEWAY, e.getMessage(), request, status);
  }

  private static ResponseEntity<ApiError> error(HttpStatus status, String message, HttpServletRequest request, StatusCodeInfo opcUaStatus) {
    return ResponseEntity.status(status)
        .body(new ApiError(Instant.now(), status.value(), status.getReasonPhrase(), message, request.getRequestURI(), opcUaStatus));
  }
}

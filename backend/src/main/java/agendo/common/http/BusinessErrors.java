package agendo.common.http;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.UUID;

@RestControllerAdvice
class BusinessErrors {
    @ExceptionHandler(BusinessRequest.Failure.class)
    ResponseEntity<BusinessRequest.ErrorBody> handle(BusinessRequest.Failure failure) {
        return ResponseEntity.status(failure.status()).body(new BusinessRequest.ErrorBody(
                failure.code(), failure.getMessage(), UUID.randomUUID()));
    }
}

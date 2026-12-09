package agendo.asset.controller;

import agendo.asset.service.AssetService.Failure;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class AssetErrors {
    @ExceptionHandler(Failure.class)
    ResponseEntity<?> failure(Failure failure) {
        return AssetController.failure(failure);
    }
}

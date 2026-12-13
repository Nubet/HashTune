package com.norbertfila.hashtune.controller.indexing;

import com.norbertfila.hashtune.service.fingerprint.BenchmarkContextService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class BenchmarkContextController {
    private final BenchmarkContextService service;

    @GetMapping("/api/v1/admin/benchmark-context")
    @PreAuthorize("hasRole('ADMIN')")
    public BenchmarkContextService.Context context() {
        return service.snapshot();
    }
}

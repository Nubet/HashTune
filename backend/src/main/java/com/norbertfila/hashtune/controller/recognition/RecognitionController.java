package com.norbertfila.hashtune.controller.recognition;

import com.norbertfila.hashtune.controller.AudioInputMapper;
import com.norbertfila.hashtune.dto.response.HistoryResponse;
import com.norbertfila.hashtune.dto.response.RecognitionResponse;
import com.norbertfila.hashtune.entity.identity.ExternalIdentity;
import com.norbertfila.hashtune.entity.recognition.RecognitionSource;
import com.norbertfila.hashtune.mapper.RecognitionMapper;
import com.norbertfila.hashtune.security.AuthenticatedIdentityResolver;
import com.norbertfila.hashtune.service.recognition.RecognitionService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class RecognitionController {
    private final RecognitionService service;
    private final AuthenticatedIdentityResolver identityResolver;

    @PostMapping(value = "/admin/benchmark-recognitions", consumes = "multipart/form-data")
    @PreAuthorize("hasRole('ADMIN')")
    public RecognitionResponse benchmark(Authentication authentication, @RequestPart("file") MultipartFile file) {
        var result = service.benchmark(owner(authentication), AudioInputMapper.from(file));
        return RecognitionMapper.toResponse(result, result.trackId() == null ? null : service.track(result.trackId()));
    }

    @PostMapping(value = "/recognitions", consumes = "multipart/form-data")
    public RecognitionResponse recognize(
            Authentication authentication,
            @RequestPart("file") MultipartFile file,
            @RequestParam(defaultValue = "AUDIO_FILE") RecognitionSource source,
            @RequestParam(defaultValue = "false") boolean probe) {
        var owner = owner(authentication);
        var audio = AudioInputMapper.from(file);
        var result = probe ? service.probe(owner, audio, source) : service.recognize(owner, audio, source);
        var track = result.trackId() == null ? null : service.track(result.trackId());
        return RecognitionMapper.toResponse(result, track);
    }

    @GetMapping("/recognition-history")
    public List<HistoryResponse> history(
            Authentication authentication,
            @RequestParam(defaultValue = "25") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return service.history(owner(authentication), limit, offset).stream()
                .map(item -> RecognitionMapper.toHistoryResponse(
                        item, item.trackId() == null ? null : service.track(item.trackId())))
                .toList();
    }

    @DeleteMapping("/recognition-history")
    public ResponseEntity<Void> clearHistory(Authentication authentication) {
        service.clearHistory(owner(authentication));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/recognition-history/{id}/recording")
    public ResponseEntity<InputStreamResource> recording(
            Authentication authentication,
            @PathVariable java.util.UUID id,
            @RequestParam(defaultValue = "false") boolean download) {
        var recording = service.recording(owner(authentication), id);
        return ResponseEntity.ok()
                .contentType(contentType(recording.contentType()))
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        (download ? "attachment" : "inline") + "; filename=\"" + recording.fileName() + "\"")
                .body(new InputStreamResource(recording.content()));
    }

    private MediaType contentType(String value) {
        try {
            return MediaType.parseMediaType(value);
        } catch (IllegalArgumentException ignored) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    private ExternalIdentity owner(Authentication authentication) {
        return identityResolver.resolve(authentication);
    }
}

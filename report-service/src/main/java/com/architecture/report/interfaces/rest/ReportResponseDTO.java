package com.architecture.report.interfaces.rest;

import com.fasterxml.jackson.annotation.JsonRawValue;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReportResponseDTO {
    private String id;
    private String diagramId;
    @JsonRawValue
    private String content;
    private LocalDateTime generatedAt;
}

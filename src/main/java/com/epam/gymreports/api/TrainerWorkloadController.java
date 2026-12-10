
package com.epam.gymreports.api;

import com.epam.gymreports.service.TrainingDurationSummaryService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reports")
@ConditionalOnExpression("${gym.integrations.mongodb.enabled:false} && ${gym.reports.http.enabled:true}")
public class TrainerWorkloadController {

    private final TrainingDurationSummaryService service;

    public TrainerWorkloadController(TrainingDurationSummaryService service) {
        this.service = service;
    }

    @GetMapping("/trainers/{trainerUsername}/workload")
    public TrainerWorkloadResponse find(@PathVariable String trainerUsername,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) @Min(value = 1, message = "Choose a month between 1 and 12.")
            @Max(value = 12, message = "Choose a month between 1 and 12.") Integer month) {
        return service.report(trainerUsername, year, month);
    }
}

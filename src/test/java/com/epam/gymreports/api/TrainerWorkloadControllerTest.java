package com.epam.gymreports.api;

import com.epam.gymreports.domain.TrainerStatus;
import com.epam.gymreports.domain.TrainingDurationSummary;
import com.epam.gymreports.exception.GlobalExceptionHandler;
import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.epam.gymreports.repository.TrainingDurationSummaryRepository;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrainerWorkloadControllerTest {

    private TrainingDurationSummaryRepository repository;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        repository = mock(TrainingDurationSummaryRepository.class);
        var service = new TrainingDurationSummaryService(repository, null, null);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new TrainerWorkloadController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void returnsFilteredMonthlyWorkload() throws Exception {
        TrainingDurationSummary summary = new TrainingDurationSummary(
                "juan.perez", "Juan", "Perez", TrainerStatus.ACTIVE);
        summary.applyTraining(1, LocalDate.of(2026, 10, 20), 60, false);
        summary.applyTraining(2, LocalDate.of(2026, 11, 20), 30, false);
        when(repository.findByTrainerUsername("juan.perez")).thenReturn(Optional.of(summary));

        mockMvc.perform(get(
                        "/api/v1/reports/trainers/juan.perez/workload")
                        .param("year", "2026")
                        .param("month", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trainerUsername").value("juan.perez"))
                .andExpect(jsonPath("$.unit").value("MINUTES"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.periods.length()").value(1))
                .andExpect(jsonPath("$.periods[0].trainingDuration").value(60))
                .andExpect(jsonPath("$.periods[0].trainingHours").value(1.0));
    }

    @Test
    void rejectsMonthWithoutYear() throws Exception {
        mockMvc.perform(get(
                        "/api/v1/reports/trainers/juan.perez/workload")
                        .param("month", "10"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail")
                        .value("Provide a year when filtering by month."))
                .andExpect(jsonPath("$.errors[0].field").value("year"))
                .andExpect(jsonPath("$.errors[0].code").value("RequiredWithMonth"))
                .andExpect(jsonPath("$.errors[0].message").value("year is required when month is present."));
    }

    @Test
    void identifiesJuanInvalidMonthWithoutExposingRejectedInput() throws Exception {
        String path = "/api/v1/reports/trainers/juan.perez/workload";
        mockMvc.perform(get(path).param("year", "2026").param("month", "13"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Choose a month between 1 and 12."))
                .andExpect(jsonPath("$.errors[0].field").value("month"))
                .andExpect(jsonPath("$.errors[0].code").value("Max"))
                .andExpect(jsonPath("$.errors[0].message").value("month exceeds the allowed maximum."));

        mockMvc.perform(get(path).param("month", "private.fixture.value"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("month"))
                .andExpect(jsonPath("$.errors[0].code").value("TypeMismatch"))
                .andExpect(jsonPath("$.errors[0].message").value("month could not be converted to its declared type."))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private.fixture.value"))));
    }

    @Test
    void returnsNotFoundForUnknownTrainer() throws Exception {
        when(repository.findByTrainerUsername("luz.castro")).thenReturn(Optional.empty());

        mockMvc.perform(get(
                        "/api/v1/reports/trainers/luz.castro/workload"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("No workload report was found for this trainer."));
    }
}

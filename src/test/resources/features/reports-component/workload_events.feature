Feature: Workload changes from training and profile events

  @trainer_workload
  Scenario: Cancelling one session removes only its minutes
    Given a trainer named Luz Castro with a 60-minute session in 2026-10
    And another 45-minute session has already been recorded in the same month
    When the most recently booked session is cancelled
    Then the trainer's monthly workload shows 60 minutes and 1.00 hours

  @trainer_workload
  Scenario: Cancelling the last session preserves the period with a zero total
    Given a trainer named Ana Rojas with a 45-minute session in 2026-10
    When the most recently booked session is cancelled
    Then the trainer's monthly workload shows 0 minutes and 0.00 hours

  @trainer_workload
  Scenario: A late booking leaves a previously cancelled session out of the workload
    Given a trainer named Luz Castro whose 30-minute session in 2026-10 was cancelled before booking
    When the booking arrives after its cancellation
    Then the late booking leaves the monthly report empty

  @trainer_workload
  Scenario: A redelivered booking contributes its minutes only once
    Given a trainer named Ana Rojas with a 60-minute session in 2026-10
    When the same booking is delivered again
    Then the trainer's monthly workload shows 60 minutes and 1.00 hours

  @trainer_workload
  Scenario: Deactivating a trainer preserves the recorded workload
    Given a trainer named Luz Castro with a 45-minute session in 2026-10
    When the trainer is marked INACTIVE
    Then the trainer is INACTIVE and the monthly workload still shows 45 minutes and 0.75 hours

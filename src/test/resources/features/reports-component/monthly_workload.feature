Feature: Monthly trainer workload

  @get_trainer_workload
  Scenario: Monthly workload includes both training sessions
    Given a trainer named Luz Castro with a 60-minute session in 2026-10
    When another 45-minute session is recorded in the same month
    Then the trainer's monthly workload shows 105 minutes and 1.75 hours

  @get_trainer_workload
  Scenario: A known trainer has an empty report for a month without sessions
    Given a trainer named Luz Castro with a 60-minute session in 2026-10
    When the workload is requested for 2026-11
    Then the reply contains no periods for the known trainer

  @get_trainer_workload
  Scenario: A month filter requires a year
    Given a trainer named Ana Rojas with a 60-minute session in 2026-10
    When the workload is requested for month 10 without a year
    Then the query is rejected with status 400

  @get_trainer_workload
  Scenario: An unknown trainer has no workload report
    Given a trainer identifier with no workload report
    When the workload is requested for the unknown trainer
    Then the query is rejected with status 404

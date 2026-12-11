Feature: Rejected workload deliveries

  @trainer_workload
  Scenario Outline: The workload stays unchanged after a rejection for <reason>
    Given a trainer named Ana Rojas with a 60-minute session in 2026-10
    When Reports receives <message>
    Then the delivery appears in the dead-letter queue with reason "<reason>"
    And a new workload query shows the original projection unchanged

    Examples:
      | message                                                            | reason         |
      | a booking with malformed JSON                                       | INVALID_JSON   |
      | a booking without a duration                                        | INVALID_FIELDS |
      | a booking reusing an operation identity with a different duration     | CONFLICT       |

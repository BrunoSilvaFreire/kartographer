@smoke @integration
Feature: Hierarchical Task Progress
  Tasks report nested progress states while they execute. The scheduler attaches a
  progress registry to every task, forwards snapshots to the observer and closes any
  state the task left open when the task finishes.

  Scenario: A task reports determinate, count-only and indeterminate child progress
    Given a hierarchical progress task named "indexer" declaring 1000 "files"
    And a progress observer is recording progress events
    When we execute the progress task "indexer" with the progress observer
    Then the progress task execution should succeed
    And the progress state "root" should declare expected 1000 and unit "files"
    And the progress state "indexer/scan" should be created as a child of "root"
    And the progress state "indexer/scan" should be count-only with current 12
    And the progress state "indexer/plan" should be indeterminate
    And the progress state "indexer/read" should be determinate with total 200 and current 200
    And the progress state "indexer/read" should end before "root"
    And the progress state "root" should end DONE
    And every progress state should end in a terminal status
    And the sequences of every progress state should be strictly increasing

  Scenario: A failed task closes its progress scope as FAILED
    Given a failing progress task named "failing-indexer" declaring 10 "shards"
    And a progress observer is recording progress events
    When we execute the progress task "failing-indexer" with the progress observer
    Then the progress task execution should fail
    And the progress state "root" should end FAILED
    And the progress state "root" should have exactly one terminal event
    And every progress state should end in a terminal status

  Scenario: A closed progress scope rejects late updates
    Given a progress task named "late-update" that closes its scope and then updates it
    And a progress observer is recording progress events
    When we execute the progress task "late-update" with the progress observer
    Then the progress task execution should succeed
    And the late progress update should be rejected
    And the progress state "late-update" should end DONE
    And the progress state "late-update" should have exactly one terminal event

  Scenario: Cancelling a run closes an open progress scope and stops dependents
    Given a cancellable progress task named "worker" declaring 5 "steps"
    And a follower task named "after-worker" that waits for "worker"
    And a progress observer is recording progress events
    When we start the progress task "worker" and cancel the run once it starts
    Then the progress run should have been cancelled
    And the progress state "root" should end CANCELLED
    And the progress state "root" should have exactly one terminal event
    And the task "after-worker" should not have started

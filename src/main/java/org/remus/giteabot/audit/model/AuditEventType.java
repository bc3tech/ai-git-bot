package org.remus.giteabot.audit.model;

/** All audit event types the product emits. */
public enum AuditEventType {
    /** Workflow lifecycle — implemented. */
    PR_WORKFLOW_RUN_STARTED,
    PR_WORKFLOW_STEP_APPENDED,
    PR_WORKFLOW_RUN_COMPLETED,


    /** Agent tool-call tracing — implemented. */
    TOOL_CALL_EXECUTED,

    /** Review — implemented. */
    REVIEW_COMPLETED,
    REVIEW_FAILED,

    /** Finding posted as part of a review — implemented (v1: one event per posted review). */
    FINDING_POSTED,

    /** Grounding disposition for an individual finding — implemented. */
    FINDING_DROPPED,
    FINDING_HELD,
    FINDING_WITHDRAWN,

    /** Run-level warning that affected grounding behavior — implemented. */
    GROUNDING_WARNING
}

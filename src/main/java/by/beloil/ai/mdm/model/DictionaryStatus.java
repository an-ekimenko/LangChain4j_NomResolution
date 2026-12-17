package by.beloil.ai.mdm.model;

/**
 * Moderation and lifecycle status of a nomenclature dictionary mapping entry.
 */
public enum DictionaryStatus {
    /** Passed all automated checks (active for normalization). */
    AUTO_VERIFIED,
    /** Quarantined due to ambiguity or validation warning; awaits MDM engineer review. */
    NEEDS_REVIEW,
    /** Manually approved by MDM engineer (active for normalization). */
    APPROVED,
    /** Automatically rejected (no canonical match found yet; re-evaluated on subsequent runs). */
    REJECTED,
    /** Manually rejected by MDM engineer (permanently ignored; never re-evaluated automatically). */
    MANUALLY_REJECTED
}

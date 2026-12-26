package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** T3 attaches the real resolver and leased meta/StepContext/call evidence.
 * These are in-process owner interfaces, not public model-controlled RPCs. T1
 * implements every source/unit/cache owner; it never fabricates a T3 runtime.
 */
public final class WorkbenchRuntimePorts {
    private WorkbenchRuntimePorts() {}
    public record SignedRoleResponse(ObjectNode body,java.util.Map<String,String> headers,byte[] rawBody) {
        public SignedRoleResponse { body=body.deepCopy();headers=java.util.Map.copyOf(headers);rawBody=rawBody.clone(); }
        @Override public byte[] rawBody(){return rawBody.clone();}
    }
    /** In-process typed receipt carrying the strict 16-key semanticInputs alongside
     * verified persisted budget material and freshly recomputed actualFixedFrameDigest
     * (or explicit factOnly=true with null budget/digest and never a fabricated placeholder). */
    public record VerifiedNodeInputs(
            ObjectNode semanticInputs16,
            boolean factOnly,
            ObjectNode budgetMaterial,
            WorkbenchBudgetMaterialValidator.VerifiedBudgetMaterial verifiedBudgetMaterial,
            String actualFixedFrameDigest) {
        public VerifiedNodeInputs {
            if(semanticInputs16==null)throw WorkbenchException.fail("task_params_mismatch");
            semanticInputs16=semanticInputs16.deepCopy();
            if(factOnly){
                if(budgetMaterial!=null||verifiedBudgetMaterial!=null||actualFixedFrameDigest!=null)throw WorkbenchException.fail("task_params_mismatch");
            }else{
                if(budgetMaterial==null||verifiedBudgetMaterial==null
                        ||actualFixedFrameDigest==null||!actualFixedFrameDigest.matches("[a-f0-9]{64}")
                        ||!actualFixedFrameDigest.equals(verifiedBudgetMaterial.fixedFrameDigest()))throw WorkbenchException.fail("task_params_mismatch");
                budgetMaterial=budgetMaterial.deepCopy();
            }
        }
        @Override public ObjectNode semanticInputs16(){return semanticInputs16.deepCopy();}
        @Override public ObjectNode budgetMaterial(){return budgetMaterial==null?null:budgetMaterial.deepCopy();}
    }
    public record AcceptedLedgerRoute(String ledgerOwnerId,ObjectNode storeIdentity) {
        public AcceptedLedgerRoute { storeIdentity=storeIdentity.deepCopy(); }
    }
    public record StepLeaseFence(String storeId,String ledgerOwnerId,String leaseId,String holderId,long leaseVersion,
            String ownerTokenHash,long leaseExpiresAtMs,long stepExpiresAtMs,long issuedAtMs,long validUntilMs) {}
    public interface AcceptedLedgerRouteResolver {
        /** Read an already registered trusted invoke route/exact store. No RPC,
         * model, client URL, future attempt or invented store identity here. */
        AcceptedLedgerRoute requireRegistered(long actorUserId,String sessionId,String runId,String invokeTraceId);
    }
    public interface RoleResolver {
        /** Existing Java provider/profile purpose checks, secure transient role
         * body/headers and WB2R signature remain the actual T3 resolver's work. */
        SignedRoleResponse resolve(WorkbenchResourceGuard.Context control,ObjectNode request,byte[] rawRequest);
        /** Re-resolve owned prompt/skills/settings without model or Key use (strict 16 keys). */
        ObjectNode semanticInputs(WorkbenchResourceGuard.Context caller,ObjectNode ownedNode,ObjectNode semanticBinding);
        /** Re-resolve and verify owned prompt/skills/tools, actual fixed-frame digest,
         * and persisted budget material. Fails closed by default so stubs cannot echo or bypass. */
        default VerifiedNodeInputs verifyNodeInputs(WorkbenchResourceGuard.Context caller,ObjectNode ownedNode,ObjectNode semanticBinding){
            throw WorkbenchException.fail("caller_not_ready");
        }
    }
    public interface StepEvidence {
        /** Verify actual enter_workbench_step+route_approved mirror and current
         * StepContext in the registered exact RunStore; never manufacture IDs. */
        StepLeaseFence requireApprovedRouteStep(WorkbenchResourceGuard.Context caller,ObjectNode routeBinding,ObjectNode stepContext);
        /** Closed A1 completion versus absent/explicit replay-authorized new
         * dispatch is an actual lifecycle distinction, never attempt-name based.
         * For a sealed dispatch, originalReceipt is the prior Java I: reject an
         * already durable winner; require exact registered absent or real original
         * replay_authorizer new-call approval before a new immutable I is made.
         * This check runs before the Java transaction; it may use authenticated
         * RunStore evidence, not fabricate it or call a model. */
        void requireInputPhase(WorkbenchResourceGuard.Context caller,String phase,ObjectNode originalReceipt,ObjectNode stepContext);
        /** Confirm all required logical results/ordinary final answer from the
         * actual registered RunStore and durable budget outcome, without
         * forcing a plain ModelResponse into SummaryResultRef or inventing done. */
        ObjectNode requireJobCompletion(WorkbenchResourceGuard.Context caller,ObjectNode ownedLogicalPlan);
        /** Read only the existing authenticated durable completion mirror; no
         * RPC/model/SDK while a Java source/manifest transaction is open. */
        boolean jobCompletionObserved(WorkbenchResourceGuard.Context caller,ObjectNode ownedLogicalPlan);
    }
    public interface ReplayAuthorizer {
        /** Only a distinct newly confirmed run/call with real closed proof. */
        boolean permitsNewCall(WorkbenchResourceGuard.Context current,ObjectNode previousOwner,ObjectNode closedLedgerProof);
    }
}

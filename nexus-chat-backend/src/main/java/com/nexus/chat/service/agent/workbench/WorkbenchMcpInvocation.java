package com.nexus.chat.service.agent.workbench;

/** A typed, strictly scoped callback binding, never a model argument. */
public final class WorkbenchMcpInvocation implements AutoCloseable {
    private static final ThreadLocal<WorkbenchResourceGuard.Context> CURRENT=new ThreadLocal<>();
    private WorkbenchMcpInvocation(WorkbenchResourceGuard.Context ctx){
        if(CURRENT.get()!=null)throw WorkbenchException.denied("caller_context_invalid");CURRENT.set(ctx);
    }
    public static WorkbenchMcpInvocation install(WorkbenchResourceGuard.Context ctx){return new WorkbenchMcpInvocation(ctx);}
    public static WorkbenchResourceGuard.Context require(){
        var ctx=CURRENT.get();if(ctx==null||!"data".equals(ctx.kind()))throw WorkbenchException.denied("caller_context_missing");return ctx;
    }
    @Override public void close(){CURRENT.remove();}
}

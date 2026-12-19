package cn.lccmtr.mixin;

import cn.lccmtr.mtr.SplitService;
import org.mtr.core.data.Depot;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "org.mtr.core.data.Depot", remap = false)
abstract class MtrDepotMixin {
    /**
     * MTR clears the path finder state every time generateMainRoute is called.
     * A second call while the first one is walking the rails discards the
     * in-flight job and starts it over. Multi-endpoint depots can receive
     * several update notifications for one edit, which used to make this
     * happen repeatedly on the server thread.
     */
    @Unique private boolean lccmtr$generating;
    @Unique private String lccmtr$generationKey;
    @Unique private Object lccmtr$nextGenerationCallback;
    @Unique private String lccmtr$nextGenerationKey;
    @Unique private long lccmtr$lastGenerationNanos;

    /** Coalesce identical notifications emitted in one update burst. */
    @Unique private static final long LCCMTR_DUPLICATE_WINDOW_NANOS = 5_000_000_000L;

    @Inject(method = "updateData", at = @At("RETURN"))
    private void lccmtr$guardPlan(CallbackInfo ci) {
        if (cn.lccmtr.mtr.TimetableService.ownsNative(this)) cn.lccmtr.mtr.TimetableService.clearNative((Depot)(Object)this);
    }

    @Unique private Object lccmtr$normal;
    @Inject(method = "writeRouteCache", at = @At("HEAD"))
    private void lccmtr$choose(CallbackInfo ci) { lccmtr$normal = SplitService.select(this); }
    @Inject(method = "writeRouteCache", at = @At("RETURN"))
    private void lccmtr$restore(CallbackInfo ci) { SplitService.restore(this, lccmtr$normal); lccmtr$normal = null; }

    @Inject(method = "generateMainRoute", at = @At("HEAD"), cancellable = true)
    private void lccmtr$refresh(@Coerce Object callback, CallbackInfo ci) {
        if (!SplitService.isMulti(this)) {
            lccmtr$generating = false;
            lccmtr$generationKey = null;
            lccmtr$nextGenerationCallback = null;
            lccmtr$nextGenerationKey = null;
            return;
        }

        String key = SplitService.generationKey(this);
        long now = System.nanoTime();
        if (lccmtr$generating) {
            // Keep the latest callback: it belongs to the latest update response.
            lccmtr$nextGenerationCallback = callback;
            lccmtr$nextGenerationKey = key;
            ci.cancel();
            return;
        }

        if (key.equals(lccmtr$generationKey)
                && now - lccmtr$lastGenerationNanos < LCCMTR_DUPLICATE_WINDOW_NANOS) {
            // The previous build already satisfied this request. Complete the
            // callback instead of letting MTR start another expensive rebuild.
            SplitService.completeGeneration(callback);
            ci.cancel();
            return;
        }

        lccmtr$generating = true;
        lccmtr$generationKey = key;
        try {
            SplitService.refresh(this);
        } catch (RuntimeException | Error failure) {
            lccmtr$generating = false;
            throw failure;
        }
    }

    @Inject(method = "updateGenerationStatus(Lorg/mtr/core/data/Depot$GeneratedStatus;JJLjava/lang/String;)V", at = @At("RETURN"))
    private void lccmtr$finishGeneration(Depot.GeneratedStatus status, long failedStart, long failedEnd, String message, CallbackInfo ci) {
        if (!lccmtr$generating) return;

        lccmtr$generating = false;
        lccmtr$lastGenerationNanos = System.nanoTime();
        lccmtr$generationKey = SplitService.generationKey(this);

        Object callback = lccmtr$nextGenerationCallback;
        String nextKey = lccmtr$nextGenerationKey;
        lccmtr$nextGenerationCallback = null;
        lccmtr$nextGenerationKey = null;
        if (callback == null && nextKey == null) return;

        // A duplicate request received while the path was being built is
        // already satisfied by this completion. Only rebuild when its input
        // changed during the in-flight generation.
        if (!SplitService.isMulti(this) || lccmtr$generationKey.equals(nextKey)) {
            SplitService.completeGeneration(callback);
            return;
        }

        // Start the latest request through the normal entry point. The HEAD
        // injection will mark it as in-flight and refresh the split runtime.
        SplitService.generateMainRoute(this, callback);
    }
}

package cn.lccmtr.mixin;

import cn.lccmtr.mtr.ServiceState;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.core.serializer.WriterBase;

@Pseudo
@Mixin(targets = {"org.mtr.core.data.Depot", "org.mtr.core.data.Siding"}, remap = false)
abstract class MtrServiceMixin implements ServiceState {
    @Unique private String lccmtr$settings = "";
    @Unique private Object lccmtr$session;
    public String lccmtr$config() { return lccmtr$settings; }
    public void lccmtr$config(String value) { lccmtr$settings = value; }
    public Object lccmtr$runtime() { return lccmtr$session; }
    public void lccmtr$runtime(Object value) { lccmtr$session = value; }

    @Inject(method = "<init>(Lorg/mtr/core/serializer/ReaderBase;Lorg/mtr/core/data/Data;)V", at = @At("RETURN"))
    private void lccmtr$read(ReaderBase reader, @Coerce Object data, CallbackInfo ci) {
        lccmtr$settings = reader.getString("lccmtrService", reader.getString("lccucService", ""));
    }

    @Inject(method = "serializeFullData", at = @At("RETURN"))
    private void lccmtr$write(WriterBase writer, CallbackInfo ci) {
        if (!lccmtr$settings.isEmpty()) writer.writeString("lccmtrService", lccmtr$settings);
    }
}

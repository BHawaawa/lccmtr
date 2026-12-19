package cn.lccmtr.mtr;

/** Stored on the actual MTR object, so worlds and dimensions never share settings. */
public interface ServiceState {
    String lccmtr$config();
    void lccmtr$config(String value);
    Object lccmtr$runtime();
    void lccmtr$runtime(Object value);
}

package dev.caraalink.apps;

import android.view.Surface;

/** 以 shell 身份运行的辅助进程。只有本应用能拿到这个 Binder。 */
interface IAppDisplay {
    /** 建立（或改接）车载虚拟显示器，返回 displayId。 */
    int attach(in Surface surface, int width, int height, int dpi);
    /** 画面暂时没有去处，显示器和里面的应用继续存活。 */
    void detach();
    /** 在车载显示器上打开应用；已经在手机上运行时整个任务移过来，导航不中断。 */
    String open(String component);
    boolean isShowing();
    oneway void touch(int action, in int[] ids, in float[] xs, in float[] ys, long downTime);
    oneway void key(int keyCode);
    /** 撤掉显示器，应用回到手机屏幕。 */
    void release();
}

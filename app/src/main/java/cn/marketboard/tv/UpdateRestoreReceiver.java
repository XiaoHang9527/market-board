package cn.marketboard.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 安装成功后尝试返回菜牌，厂商系统限制后台启动时由摊主从应用列表打开。 */
public final class UpdateRestoreReceiver extends BroadcastReceiver {
    private static final String TAG = "MarketBoardUpdate";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            relaunch(context);
        }
    }

    private static void relaunch(Context context) {
        Intent board = new Intent(context, BoardActivity.class);
        board.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            context.startActivity(board);
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot relaunch board after update", error);
        }
    }
}

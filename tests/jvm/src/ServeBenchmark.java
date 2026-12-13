import com.jhonju.ps3netsrv.app.PS3NetSrvApp;
import com.jhonju.ps3netsrv.app.SettingsService;
import com.jhonju.ps3netsrv.server.PS3NetSrvTask;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkDisc;
import com.jhonju.ps3netsrv.server.enums.EListType;

import java.nio.file.Paths;
import java.util.Collections;

/** Host harness for testing the actual server and game assets without an Android device. */
public class ServeBenchmark {
  public static void main(String[] args) {
    int port = Integer.parseInt(args[1]);
    android.content.Context context = PS3NetSrvApp.getAppContext();
    context.getAssets().setBenchmarkAssets(Paths.get(args[0]));
    if (!BenchmarkDisc.isAvailable(context)) {
      throw new IllegalArgumentException("Expected the PS3 benchmark assets in " + args[0]);
    }
    SettingsService.setReadOnly(true);
    SettingsService.setBenchmarkEnabled(true);
    PS3NetSrvTask server = new PS3NetSrvTask(port, Collections.emptyList(), 4, Collections.emptySet(),
        EListType.LIST_TYPE_NONE, (worker, error) -> error.printStackTrace(),
        context.getContentResolver(), context);
    server.setOnStarted(() -> System.out.println("NETISO port " + port + " serving /" + BenchmarkDisc.PATH));
    Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
    server.run();
  }
}

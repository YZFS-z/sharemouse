import com.sharemouse.pad.QrDecoder;
import com.sharemouse.pad.PhoneClient;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

/**
 * QrDecoder JVM 单测 —— 用被控端 qrcode.js 真实生成的二维码向量验证解码链路。
 * 向量文件 phone/tools/vectors/qr_join.txt 由 node + webpad_web/js/qrcode.js 生成，
 * 保证「被控端画出来的码」能被「控制端解码器」读出来。
 */
public class QrDecoderTest {
    static int pass = 0, fail = 0;
    static void ok(boolean c, String name) {
        if (c) { pass++; System.out.println("  ok  " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }

    public static void main(String[] args) throws Exception {
        String vec = args.length > 0 ? args[0] : "phone/tools/vectors/qr_join.txt";
        List<String[]> cases = readCases(vec);
        ok(cases.size() >= 3, "读到 " + cases.size() + " 个二维码向量");

        QrDecoder dec = new QrDecoder();
        for (String[] c : cases) {
            String url = c[0];
            int n = Integer.parseInt(c[1]);
            boolean[][] m = QrDecoder.parseMatrix(c[2].split("\n"), n);

            // 渲染成 ARGB 像素（放大 6 倍 + 4 模块静区）后解码
            int[] px = QrDecoder.render(m, 6, 4);
            int side = (int) Math.sqrt(px.length);   // 正方形图边长
            String got = dec.decodeArgb(px, side, side);
            ok(url.equals(got), "解码: " + url + " -> " + got);

            // 解出的 URL 能被 PhoneClient 解析成正确目标
            PhoneClient.Target t = PhoneClient.parseJoinUrl(got == null ? "" : got);
            ok(t != null, "parseJoinUrl 非空: " + url);
            if (t != null) {
                ok(t.token.length() == 6, "token 6 位: " + t.token + " (" + url + ")");
                ok(t.port == 24805, "端口 24805 (" + url + ")");
                ok(t.host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+"), "host 是 IP: " + t.host);
            }
        }

        // 非二维码 / 空输入应安全返回 null，不抛异常
        ok(dec.decodeArgb(new int[64 * 64], 64, 64) == null, "全白图返回 null");
        ok(dec.decodeArgb(null, 0, 0) == null, "空输入返回 null");
        byte[] tiny = new byte[10];
        ok(dec.decodeYuv(tiny, 100, 100) == null, "NV21 数据不足返回 null");

        System.out.println("\n结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    /** 读向量文件，每组返回 {URL, N, 矩阵文本}。 */
    static List<String[]> readCases(String path) throws Exception {
        List<String[]> out = new ArrayList<String[]>();
        BufferedReader br = new BufferedReader(new FileReader(path));
        String line;
        String url = null, n = null;
        StringBuilder rows = new StringBuilder();
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("URL=")) {
                url = line.substring(4);
                rows.setLength(0);
            } else if (line.startsWith("N=")) {
                n = line.substring(2);
            } else if (url != null) {
                if (rows.length() > 0) rows.append("\n");
                rows.append(line);
                int expect = Integer.parseInt(n);
                if (rows.toString().split("\n").length == expect) {
                    out.add(new String[]{url, n, rows.toString()});
                    url = null; n = null; rows.setLength(0);
                }
            }
        }
        br.close();
        return out;
    }
}

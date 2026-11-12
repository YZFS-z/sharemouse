import com.sharemouse.pad.HidMapping;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** HidMapping 纯 JVM 回归：按钮位、十字键 hat、摇杆量化、helper 命令格式。 */
public class HidMappingTest {
    private static int pass, fail;

    private static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  PASS  " + name); }
        else { fail++; System.out.println("  FAIL  " + name + "  " + detail); }
    }

    private static Set<String> keys(String... k) {
        return new HashSet<String>(Arrays.asList(k));
    }

    public static void main(String[] args) {
        System.out.println("=== HidMapping ===");

        check("空状态 mask=0", HidMapping.buttonMask(keys()) == 0, "");
        check("null 状态安全", HidMapping.buttonMask(null) == 0, "");
        check("A → bit0", HidMapping.buttonMask(keys("a")) == HidMapping.BTN_A, "");
        check("B → bit1", HidMapping.buttonMask(keys("b")) == HidMapping.BTN_B, "");
        check("X → bit3 (Generic.kl key 307 BUTTON_X)",
                HidMapping.buttonMask(keys("x")) == (1 << 3), "");
        check("Y → bit4 (Generic.kl key 308 BUTTON_Y)",
                HidMapping.buttonMask(keys("y")) == (1 << 4), "");
        check("L1 → bit6", HidMapping.buttonMask(keys("l1")) == (1 << 6), "");
        check("R1 → bit7", HidMapping.buttonMask(keys("r1")) == (1 << 7), "");
        check("L2 → bit8", HidMapping.buttonMask(keys("l2")) == (1 << 8), "");
        check("R2 → bit9", HidMapping.buttonMask(keys("r2")) == (1 << 9), "");
        check("SELECT → bit10", HidMapping.buttonMask(keys("select")) == (1 << 10), "");
        check("START → bit11", HidMapping.buttonMask(keys("start")) == (1 << 11), "");
        check("HOME → MODE bit12", HidMapping.buttonMask(keys("home")) == (1 << 12), "");
        check("ABXY 同位叠加",
                HidMapping.buttonMask(keys("a", "b", "x", "y")) == ((1 << 0) | (1 << 1) | (1 << 3) | (1 << 4)), "");
        check("未知键被忽略", HidMapping.buttonMask(keys("zzz", "a")) == HidMapping.BTN_A, "");

        check("hat 回中 = 0", HidMapping.hat(keys()) == 0, "");
        check("hat 上 = 1", HidMapping.hat(keys("up")) == 1, "");
        check("hat 右上 = 2", HidMapping.hat(keys("up", "right")) == 2, "");
        check("hat 右 = 3", HidMapping.hat(keys("right")) == 3, "");
        check("hat 右下 = 4", HidMapping.hat(keys("right", "down")) == 4, "");
        check("hat 下 = 5", HidMapping.hat(keys("down")) == 5, "");
        check("hat 左下 = 6", HidMapping.hat(keys("down", "left")) == 6, "");
        check("hat 左 = 7", HidMapping.hat(keys("left")) == 7, "");
        check("hat 左上 = 8", HidMapping.hat(keys("left", "up")) == 8, "");
        check("hat 同时按上+下不产生非法值",
                HidMapping.hat(keys("up", "down")) == 1, "");

        check("axis 中位 = 0", HidMapping.axis(0f) == 0, "");
        check("axis 满左 = -32767", HidMapping.axis(-1f) == -32767,
                "got=" + HidMapping.axis(-1f));
        check("axis 满右 = 32767", HidMapping.axis(1f) == 32767, "");
        check("axis 超范围被夹住", HidMapping.axis(9f) == 32767
                && HidMapping.axis(-9f) == -32767, "");
        check("axis 半程", HidMapping.axis(0.5f) == 16384, "");

        check("扳机按下给满", HidMapping.trigger(keys("l2"), "l2") == 255, "");
        check("扳机松开归零", HidMapping.trigger(keys("l1"), "l2") == 0, "");

        String cmd = HidMapping.command(-1f, 0f, 0.5f, 0f, keys("a", "l2", "up"));
        String want = "S -32767 0 16384 0 255 0 257 1\n";
        check("命令格式与字段顺序", cmd.equals(want), "got=" + cmd.replace("\n", "\\n"));
        check("命令以换行结尾", cmd.endsWith("\n"), "");
        String idle = HidMapping.command(0f, 0f, 0f, 0f, keys());
        check("空闲命令全零且 hat=0", idle.equals("S 0 0 0 0 0 0 0 0\n"),
                "got=" + idle.replace("\n", "\\n"));

        System.out.println("\n结果：" + pass + " 通过 / " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}

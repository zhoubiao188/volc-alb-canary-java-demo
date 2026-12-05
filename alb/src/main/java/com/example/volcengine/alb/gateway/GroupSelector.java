package com.example.volcengine.alb.gateway;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 蓝绿两组之间的平滑加权轮询（Smooth Weighted Round Robin）。
 *
 * 与"随机 10%"相比，SWRR 能保证任意连续的小窗口内流量比例都稳定，
 * 这样灰度期间观察到的错误率才可信；随机权重在小样本下抖动会很大。
 */
@Component
public class GroupSelector {

    private final AtomicInteger blueWeight = new AtomicInteger(100);
    private final AtomicInteger greenWeight = new AtomicInteger(0);

    private int blueCurrent = 0;
    private int greenCurrent = 0;

    public GroupSelector(AlbProperties properties) {
        setWeights(properties.getBlueWeight(), properties.getGreenWeight());
    }

    public synchronized void setWeights(int blue, int green) {
        if (blue < 0 || green < 0 || blue + green <= 0) {
            throw new IllegalArgumentException("weights must be >= 0 and at least one > 0");
        }
        blueWeight.set(blue);
        greenWeight.set(green);
        blueCurrent = 0;
        greenCurrent = 0;
    }

    public synchronized String nextGroup() {
        int blue = blueWeight.get();
        int green = greenWeight.get();
        int total = blue + green;
        if (total <= 0) {
            return null;
        }
        blueCurrent += blue;
        greenCurrent += green;
        if (blueCurrent >= greenCurrent) {
            blueCurrent -= total;
            return "blue";
        }
        greenCurrent -= total;
        return "green";
    }

    public int weightOf(String group) {
        if ("blue".equals(group)) {
            return blueWeight.get();
        }
        if ("green".equals(group)) {
            return greenWeight.get();
        }
        return 0;
    }

    public Map<String, Integer> weights() {
        Map<String, Integer> result = new LinkedHashMap<>();
        result.put("blue", blueWeight.get());
        result.put("green", greenWeight.get());
        return result;
    }
}

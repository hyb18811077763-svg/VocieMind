package com.xiaomi.eagle.service;

import com.xiaomi.eagle.entity.Product;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 模拟爬虫 —— MVP 版的「爬虫平台代理抓取」。
 *
 * <p>真实环境这里是「采风工程提交任务 → 爬虫平台带代理 → 抓完回传」；MVP 用本地生成器
 * 产出与京东评论接口同构的原始 JSON 记录，保证整条链路（采集 → 识别 → 入库 → 聚合）真实可跑。
 */
@Component
public class MockCrawler {

    private static final String[] GOOD = {
            "手机收到货了，质量很好，拍照很清晰，续航给力，完全值得推荐。",
            "用了两周，整体体验很好，运行流畅不卡顿，手感舒服，颜值高。",
            "性价比很高，做工精致，屏幕显示细腻，电池续航一整天，很满意。",
            "系统很流畅没有广告，充电速度很快，拍照很清晰，值得买。",
            "包装完好，发货很快，客服态度好，质量可靠，强烈推荐。",
            "影像系统很给力，徕卡镜头拍得很好，出片率很高，运行流畅。",
            "外观漂亮，手感出色，续航给力，非常满意的一次购物。",
            "性能强，跑分高，散热好，屏幕高刷很丝滑，值得推荐。"
    };

    private static final String[] MID = {
            "整体还可以，屏幕一般，系统流畅度中规中矩，价格凑合能用。",
            "一般般，外观普通，拍照还可以，续航普通，将就一下。",
            "还可以吧，配置中规中矩，物流慢但是包装完好，不功不过。",
            "普通水平，没有特别惊喜也没有明显问题，平常心看待。",
            "中规中矩，感觉一般般，功能正常，就是广告有点多。"
    };

    private static final String[] BAD = {
            "主板发热很严重，拍照画质差，续航很差，已经准备退货了。",
            "手机很烫手，系统卡顿，屏幕偏色，做工差掉漆，失望透顶。",
            "用了一天就坏了，充电充不进电，售后不理人，已投诉维权。",
            "相机画质很差，拍照糊，主板发热严重，降频卡顿，不推荐。",
            "质量太差了，塑料感严重，划痕明显，噪音大续航差，很后悔。",
            "屏幕绿屏了，触控失灵，客服推诿不让退，垃圾产品。",
            "电池虚标，续航差劲，系统臃肿更新后变卡，劝退。",
            "摄像头失灵，成像差，长时间使用很烫，只能退货维权。"
    };

    /** 抓取指定商品 / 渠道下的评论。 */
    public List<RawComment> fetch(String platform, Product product, int count) {
        List<RawComment> list = new ArrayList<>(count);
        Random random = ThreadLocalRandom.current();
        for (int i = 0; i < count; i++) {
            double r = random.nextDouble();
            String content;
            int score;
            if (r < 0.68) {
                content = GOOD[random.nextInt(GOOD.length)];
                score = 4 + random.nextInt(2);
            } else if (r < 0.88) {
                content = MID[random.nextInt(MID.length)];
                score = 3;
            } else {
                content = BAD[random.nextInt(BAD.length)];
                score = 1 + random.nextInt(2);
            }
            // 最近 7 天内随机时间
            LocalDateTime publishTime = LocalDateTime.now()
                    .minusMinutes(random.nextInt(7 * 24 * 60))
                    .withSecond(0).withNano(0);
            boolean appended = random.nextDouble() < 0.18;
            String platformCommentId = platform + "-" + product.getId() + "-"
                    + System.currentTimeMillis() + "-" + i + "-" + random.nextInt(100000);
            list.add(RawComment.of(platformCommentId, content, score, publishTime, appended));
        }
        return list;
    }
}

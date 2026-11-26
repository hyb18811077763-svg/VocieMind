package com.xiaomi.eagle.nlp;

import java.util.List;

/**
 * 四级标签体系（一级模块 → 二级细分 → 三级评价对象 → 四级正 / 负向）。
 *
 * <p>三级标签本身通常不带情感，四级才是「三级 + 正向 / 负向」。
 */
public final class TagTaxonomy {

    private TagTaxonomy() {
    }

    /** 三级标签定义。 */
    public record L3Def(String l1, String l2, String l3,
                        List<String> positiveWords, List<String> negativeWords) {
    }

    public static final String L1_PRODUCT = "产品体验";
    public static final String L1_SALES = "销售服务";
    public static final String L1_AUDIENCE = "服务受众";
    public static final String L1_BRAND = "品牌宣传";

    /** 完整标签体系。 */
    public static final List<L3Def> DEFS = List.of(
            // ---------- 产品体验 ----------
            new L3Def(L1_PRODUCT, "性能配置", "运行速度",
                    List.of("流畅", "很快", "反应快", "不卡", "顺滑"), List.of("卡顿", "很慢", "反应慢", "降频")),
            new L3Def(L1_PRODUCT, "性能配置", "处理器性能",
                    List.of("性能强", "跑分高", "旗舰芯片"), List.of("处理器不行", "芯片差")),
            new L3Def(L1_PRODUCT, "影像拍照", "相机画质",
                    List.of("拍照清晰", "画质好", "拍得好", "徕卡", "摄影", "影像", "长焦", "变焦"),
                    List.of("拍照糊", "画质差", "拍照不清晰", "成像差")),
            new L3Def(L1_PRODUCT, "影像拍照", "拍照体验",
                    List.of("随手拍", "抓拍", "夜景好"), List.of("拍照卡", "对焦慢")),
            new L3Def(L1_PRODUCT, "屏幕显示", "屏幕素质",
                    List.of("屏幕清晰", "显示细腻", "高刷", "2k", "护眼", "分辨率高"),
                    List.of("屏幕差", "分辨率低", "偏色", "绿屏", "亮度低")),
            new L3Def(L1_PRODUCT, "屏幕显示", "触控手感",
                    List.of("触控灵敏", "丝滑", "跟手"), List.of("触控失灵", "断触")),
            new L3Def(L1_PRODUCT, "续航充电", "电池续航",
                    List.of("续航给力", "电池大", "一整天", "续航长"), List.of("续航差", "耗电快", "掉电快")),
            new L3Def(L1_PRODUCT, "续航充电", "充电速度",
                    List.of("充电快", "闪充", "充电快充"), List.of("充电慢", "充不进电")),
            new L3Def(L1_PRODUCT, "发热散热", "主板发热",
                    List.of("散热好", "温度低"), List.of("主板发热", "烫手", "发热严重", "很烫", "发热")),
            new L3Def(L1_PRODUCT, "发热散热", "系统温度",
                    List.of("散热优秀"), List.of("降频", "温度高", "烫")),
            new L3Def(L1_PRODUCT, "质量做工", "做工质感",
                    List.of("做工精致", "质感好", "用料足", "手感好"), List.of("做工差", "塑料感", "开裂", "掉漆", "廉价")),
            new L3Def(L1_PRODUCT, "质量做工", "零部件质量",
                    List.of("质量可靠"), List.of("坏了", "失灵", "故障", "修不好", "按键失灵")),
            new L3Def(L1_PRODUCT, "系统软件", "系统流畅度",
                    List.of("系统流畅", "功能多", "没广告", "很流畅"), List.of("系统卡", "广告多", "臃肿", "更新后变卡", "卡")),
            new L3Def(L1_PRODUCT, "系统软件", "系统功能",
                    List.of("功能强大"), List.of("功能阉割", "不能升级", "缺功能")),
            new L3Def(L1_PRODUCT, "外观设计", "外观颜值",
                    List.of("颜值高", "好看", "漂亮", "轻薄", "手感出色"), List.of("不好看", "笨重", "太大", "颜值低")),
            // ---------- 销售服务 ----------
            new L3Def(L1_SALES, "物流配送", "配送速度",
                    List.of("发货快", "送得快", "次日达", "物流快"), List.of("发货慢", "迟迟不发货", "物流慢", "配送慢")),
            new L3Def(L1_SALES, "物流配送", "包装保护",
                    List.of("包装完好", "包装严实"), List.of("包装破损", "碎屏", "压坏", "包装简陋")),
            new L3Def(L1_SALES, "售后服务", "客服服务",
                    List.of("客服态度好", "售后好", "解决快", "服务好"), List.of("客服差", "不理人", "推诿", "售后差", "态度差")),
            new L3Def(L1_SALES, "售后服务", "退换货",
                    List.of("退货快", "退款快"), List.of("退款难", "不让退", "维权", "售后推诿")),
            new L3Def(L1_SALES, "价格促销", "价格优惠",
                    List.of("便宜", "实惠", "降价", "性价比高", "优惠大", "划算"), List.of("先涨后降", "虚假优惠", "原价太高")),
            new L3Def(L1_SALES, "价格促销", "赠品服务",
                    List.of("赠品多", "有赠品"), List.of("没有赠品", "赠品差")),
            // ---------- 服务受众 ----------
            new L3Def(L1_AUDIENCE, "用户群体", "适用人群",
                    List.of("适合学生", "适合老人", "长辈用", "商务", "送人合适"), List.of()),
            // ---------- 品牌宣传 ----------
            new L3Def(L1_BRAND, "品牌认知", "品牌形象",
                    List.of("品牌值得信赖", "老品牌", "放心", "值得信赖"), List.of("品牌不行", "信任崩塌", "口碑差"))
    );
}

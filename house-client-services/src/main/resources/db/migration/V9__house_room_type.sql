-- =============================================================================
-- V9：房屋增加户型（room_type）
--
-- 背景：house_room 原来只有建筑面积，客户问"3室1厅2卫、110平左右"时，
--       模型要么含糊其辞，要么直接编一个户型——两个都是错的。
--
-- 口径：
--   * 户型是登记信息，代码不得按面积推断（否则同一面积段的商业/住宅会被混为一谈）；
--   * 生产数据应由业务系统导入，这里只给演示种子按面积补一版，便于本地演示可答；
--   * 未登记就保持 NULL，工具与提示词会如实说"户型未登记"。
-- =============================================================================

SET NAMES utf8mb4;

ALTER TABLE house_room
    ADD COLUMN room_type VARCHAR(32) NULL COMMENT '户型，如 3室2厅2卫；NULL=未登记' AFTER planned_usage;

-- 演示种子回填（仅 NULL 行；真实项目请改为业务导入）
UPDATE house_room
SET room_type = CASE
    WHEN building_area IS NULL THEN NULL
    WHEN building_area >= 140 THEN '4室2厅2卫'
    WHEN building_area >= 115 THEN '3室2厅2卫'
    WHEN building_area >= 100 THEN '3室2厅1卫'
    WHEN building_area >= 85  THEN '2室1厅1卫'
    WHEN building_area >= 65  THEN '2室1厅1卫'
    ELSE '1室1厅1卫'
END
WHERE room_type IS NULL;

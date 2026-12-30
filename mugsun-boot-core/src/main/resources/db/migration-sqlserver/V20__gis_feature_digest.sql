-- NULL 为升级前待回填图层；正文保存时写入 source_digest 并将 feature_digest 置 pending，完整重建后两者相等。
ALTER TABLE gis_layer ADD source_digest NVARCHAR(64);
ALTER TABLE gis_layer ADD feature_digest NVARCHAR(64);
GO

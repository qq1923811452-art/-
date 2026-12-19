内置模型：isnet-anime-int8.onnx（动漫立绘抠图专用 IS-Net，INT8 动态量化，约 42 MB）

- 来源：https://github.com/danielgatis/rembg/releases/tag/v0.0.0 (isnet-anime.onnx)
  上游 IS-Net: https://github.com/xuebinqin/DIS (Apache-2.0)；anime-seg 权重以其仓库 LICENSE 为准
- 输入：img [1,3,1024,1024] NCHW，RGB，(pixel/255 - 0.5)
- 输出：mask [1,1,1024,1024] logits，取 sigmoid 作为 alpha
- 推理：ONNX Runtime Android，优先 NNAPI（能用 GPU/NPU 就用），失败自动回落 CPU
- 全流程本地离线，结果只缓存在 filesDir/era-cutout-cache/

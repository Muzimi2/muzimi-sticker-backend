"""Shared PyTorch multi-frame visual Emoji multi-label classifier, ASL loss, and 1~2 Emoji decoder.

Used identically in Google Colab Pro training and local RTX 4060 inference (`pack/vlm.py --provider local`).
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image
import torch
import torch.nn as nn
import torch.nn.functional as F

DEFAULT_BACKBONE_NAME = "hf-hub:SmilingWolf/wd-convnext-tagger-v3"
DEFAULT_IMG_SIZE = 256
DEFAULT_NUM_FRAMES = 4
DEFAULT_BG_RGB = (210, 214, 220)


def _create_timm_backbone(backbone_name: str, *, pretrained: bool, img_size: int) -> nn.Module:
    """Instantiate a timm feature backbone supporting both ConvNeXt and ViT/EVA02/SigLIP.

    Creates the model with its native classifier first and strips it via `reset_classifier(0)`
    so HuggingFace checkpoints (e.g. `wd-convnext-tagger-v3`) never fail strict `head.fc` loading,
    while keeping `pretrained=True` and `pretrained=False` state_dict keys 100% identical.
    """
    import timm

    model: nn.Module | None = None
    for extra in ({"img_size": img_size, "dynamic_img_size": True}, {"img_size": img_size}, {}):
        try:
            model = timm.create_model(backbone_name, pretrained=pretrained, **extra)
            break
        except TypeError:
            continue
    if model is None:
        model = timm.create_model(backbone_name, pretrained=pretrained)
    if hasattr(model, "reset_classifier"):
        model.reset_classifier(0)
    return model


def resolve_backbone_norm(backbone: nn.Module) -> tuple[tuple[float, float, float], tuple[float, float, float]]:
    """Read canonical RGB normalization (mean, std) from timm backbone config."""
    import timm

    cfg = timm.data.resolve_model_data_config(backbone)
    mean = tuple(float(x) for x in cfg.get("mean", (0.5, 0.5, 0.5)))
    std = tuple(float(x) for x in cfg.get("std", (0.5, 0.5, 0.5)))
    return mean, std  # type: ignore[return-value]


class MultiFrameEmojiClassifier(nn.Module):
    """Shared visual backbone + frame positional encoding + Temporal Transformer + Gated Attention Pooling."""

    def __init__(
        self,
        backbone_name: str = DEFAULT_BACKBONE_NAME,
        num_classes: int = 56,
        *,
        num_frames: int = DEFAULT_NUM_FRAMES,
        img_size: int = DEFAULT_IMG_SIZE,
        pretrained: bool = True,
        dropout: float = 0.3,
        temporal_heads: int = 4,
        temporal_layers: int = 1,
    ) -> None:
        super().__init__()
        self.backbone_name = backbone_name
        self.num_classes = int(num_classes)
        self.num_frames = int(num_frames)
        self.img_size = int(img_size)
        self.dropout = float(dropout)
        self.temporal_heads = int(temporal_heads)
        self.temporal_layers = int(temporal_layers)

        self.backbone = _create_timm_backbone(backbone_name, pretrained=pretrained, img_size=img_size)
        feat_dim = int(getattr(self.backbone, "num_features"))
        self.feat_dim = feat_dim

        # Ensure temporal_heads cleanly divides feat_dim
        eff_heads = temporal_heads
        while eff_heads > 1 and (feat_dim % eff_heads) != 0:
            eff_heads //= 2
        self.effective_heads = max(1, eff_heads)

        self.frame_pos = nn.Parameter(torch.zeros(1, num_frames, feat_dim))
        nn.init.trunc_normal_(self.frame_pos, std=0.02)

        if temporal_layers > 0:
            enc_layer = nn.TransformerEncoderLayer(
                d_model=feat_dim,
                nhead=self.effective_heads,
                dim_feedforward=feat_dim * 2,
                dropout=0.2,
                activation="gelu",
                batch_first=True,
                norm_first=True,
            )
            self.temporal_encoder: nn.Module | None = nn.TransformerEncoder(
                enc_layer, num_layers=temporal_layers, enable_nested_tensor=False
            )
        else:
            self.temporal_encoder = None

        attn_hidden = max(64, feat_dim // 4)
        self.attn_v = nn.Linear(feat_dim, attn_hidden)
        self.attn_u = nn.Linear(feat_dim, attn_hidden)
        self.attn_w = nn.Linear(attn_hidden, 1)

        head_hidden = max(128, feat_dim // 2)
        self.head = nn.Sequential(
            nn.LayerNorm(feat_dim * 3),
            nn.Dropout(dropout),
            nn.Linear(feat_dim * 3, head_hidden),
            nn.GELU(),
            nn.Dropout(dropout * 0.5),
            nn.Linear(head_hidden, num_classes),
        )

    def _positional_encoding(self, seq_len: int) -> torch.Tensor:
        if seq_len == self.frame_pos.shape[1]:
            return self.frame_pos
        pos = self.frame_pos.transpose(1, 2)  # (1, D, T)
        pos = F.interpolate(pos, size=seq_len, mode="linear", align_corners=False)
        return pos.transpose(1, 2)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        """Forward pass for multi-frame batch tensor `x` of shape `(B, T, 3, H, W)` -> logits `(B, C)`."""
        if x.ndim != 5:
            raise ValueError(f"Expected 5D input (B, T, 3, H, W), got shape {tuple(x.shape)}")
        bsz, t_len, c, h, w = x.shape
        flat = x.reshape(bsz * t_len, c, h, w)
        feats = self.backbone(flat)
        if feats.ndim > 2:
            feats = feats.mean(dim=tuple(range(2, feats.ndim)))
        seq = feats.reshape(bsz, t_len, self.feat_dim)
        seq = seq + self._positional_encoding(t_len)

        if self.temporal_encoder is not None:
            seq = self.temporal_encoder(seq)

        # Gated attention pooling across frames
        gate = torch.tanh(self.attn_v(seq)) * torch.sigmoid(self.attn_u(seq))
        weights = torch.softmax(self.attn_w(gate), dim=1)  # (B, T, 1)
        attn_pool = (weights * seq).sum(dim=1)
        mean_pool = seq.mean(dim=1)
        max_pool = seq.max(dim=1).values

        fused = torch.cat([attn_pool, mean_pool, max_pool], dim=-1)
        return self.head(fused)

    def export_config(
        self,
        *,
        mean: tuple[float, float, float] = (0.5, 0.5, 0.5),
        std: tuple[float, float, float] = (0.5, 0.5, 0.5),
        thresholds: list[float] | None = None,
        second_ratio: float = 0.55,
    ) -> dict[str, Any]:
        return {
            "schema_version": 1,
            "backbone_name": self.backbone_name,
            "num_classes": self.num_classes,
            "num_frames": self.num_frames,
            "img_size": self.img_size,
            "dropout": self.dropout,
            "temporal_heads": self.temporal_heads,
            "temporal_layers": self.temporal_layers,
            "mean": list(mean),
            "std": list(std),
            "thresholds": thresholds if thresholds is not None else [0.5] * self.num_classes,
            "second_ratio": float(second_ratio),
        }


class AsymmetricLoss(nn.Module):
    """Asymmetric Loss for imbalanced multi-label classification (Ridnik et al., ICCV 2021)."""

    def __init__(
        self,
        gamma_neg: float = 4.0,
        gamma_pos: float = 0.0,
        clip: float = 0.05,
        eps: float = 1e-8,
    ) -> None:
        super().__init__()
        self.gamma_neg = float(gamma_neg)
        self.gamma_pos = float(gamma_pos)
        self.clip = float(clip)
        self.eps = float(eps)

    def forward(self, logits: torch.Tensor, targets: torch.Tensor) -> torch.Tensor:
        xs_pos = torch.sigmoid(logits)
        xs_neg = 1.0 - xs_pos
        if self.clip > 0.0:
            xs_neg = (xs_neg + self.clip).clamp(max=1.0)

        los_pos = targets * torch.log(xs_pos.clamp(min=self.eps))
        los_neg = (1.0 - targets) * torch.log(xs_neg.clamp(min=self.eps))
        loss = los_pos + los_neg

        if self.gamma_neg > 0.0 or self.gamma_pos > 0.0:
            pt0 = xs_pos * targets
            pt1 = xs_neg * (1.0 - targets)
            pt = pt0 + pt1
            one_sided_gamma = self.gamma_pos * targets + self.gamma_neg * (1.0 - targets)
            one_sided_w = torch.pow((1.0 - pt).clamp(min=0.0), one_sided_gamma)
            loss = loss * one_sided_w

        return -loss.sum(dim=-1).mean()


def decode_top_emojis(
    probs: np.ndarray | list[float],
    vocab_emojis: list[str],
    thresholds: list[float] | np.ndarray | None = None,
    *,
    second_ratio: float = 0.55,
    max_emojis: int = 2,
) -> list[str]:
    """Decode calibrated multi-label probabilities into strictly 1..2 Emojis.

    Always guarantees Top-1 (largest margin `prob - threshold`), and emits Top-2 only
    when it passes its own calibrated threshold AND stays within `second_ratio` of Top-1.
    """
    p = np.asarray(probs, dtype=np.float32)
    if p.size == 0 or not vocab_emojis:
        return []
    th = (
        np.asarray(thresholds, dtype=np.float32)
        if thresholds is not None and len(thresholds) == p.size
        else np.full(p.size, 0.5, dtype=np.float32)
    )
    margins = p - th
    passed = [i for i in range(p.size) if float(margins[i]) >= 0.0]
    if passed:
        order = sorted(passed, key=lambda i: (float(margins[i]), float(p[i])), reverse=True)
    else:
        # When no class clears its calibrated threshold, fall back to highest raw probability
        # instead of picking whichever class happens to have the smallest threshold.
        order = sorted(range(p.size), key=lambda i: float(p[i]), reverse=True)
    first = order[0]
    selected = [vocab_emojis[first]]

    if max_emojis >= 2 and len(order) >= 2:
        second = order[1]
        if float(p[second]) >= float(th[second]) and float(p[second]) >= float(second_ratio) * float(p[first]):
            selected.append(vocab_emojis[second])
    return selected


def slice_keyframe_strip(
    image: Image.Image,
    *,
    num_frames: int = DEFAULT_NUM_FRAMES,
    img_size: int = DEFAULT_IMG_SIZE,
    bg_color: tuple[int, int, int] = DEFAULT_BG_RGB,
) -> list[Image.Image]:
    """Slice a horizontal contact strip from `pack/keyframes.py` back into N square RGB tiles."""
    rgb = image.convert("RGB")
    w, h = rgb.size
    # Detect horizontal strip from pack/keyframes.py (pad=4, tile_size = h - 8)
    if w > h * 1.5 and h > 24:
        pad = 4
        tile = h - 2 * pad
        inferred_n = max(1, int(round((w - pad) / (tile + pad))))
        expected_w = inferred_n * tile + (inferred_n + 1) * pad
        tiles: list[Image.Image] = []
        if abs(w - expected_w) <= 8:
            for idx in range(inferred_n):
                x0 = pad + idx * (tile + pad)
                y0 = pad
                # Inset by 1px to drop the thin 1px outline border drawn by compose_keyframe_strip
                crop = rgb.crop((x0 + 1, y0 + 1, min(w, x0 + tile - 1), min(h, y0 + tile - 1)))
                tiles.append(crop.resize((img_size, img_size), Image.Resampling.BICUBIC))
        else:
            step = w / float(num_frames)
            for idx in range(num_frames):
                x0 = int(round(idx * step))
                x1 = int(round((idx + 1) * step))
                crop = rgb.crop((x0, 0, max(x0 + 1, x1), h))
                tiles.append(crop.resize((img_size, img_size), Image.Resampling.BICUBIC))

        if len(tiles) == num_frames:
            return tiles
        idxs = [min(len(tiles) - 1, int(round(i * (len(tiles) - 1) / max(1, num_frames - 1)))) for i in range(num_frames)]
        return [tiles[i] for i in idxs]

    # Single square/portrait image fallback: letterbox onto bg_color and repeat num_frames times
    canvas = Image.new("RGB", (img_size, img_size), bg_color)
    fit = rgb.copy()
    fit.thumbnail((img_size, img_size), Image.Resampling.LANCZOS)
    canvas.paste(fit, ((img_size - fit.width) // 2, (img_size - fit.height) // 2))
    return [canvas.copy() for _ in range(num_frames)]


def frames_to_tensor(
    frames: list[Image.Image],
    *,
    img_size: int = DEFAULT_IMG_SIZE,
    mean: tuple[float, float, float] = (0.5, 0.5, 0.5),
    std: tuple[float, float, float] = (0.5, 0.5, 0.5),
) -> torch.Tensor:
    """Convert list of N RGB PIL images into normalized `(T, 3, H, W)` float32 tensor."""
    m = np.asarray(mean, dtype=np.float32).reshape(3, 1, 1)
    s = np.asarray(std, dtype=np.float32).reshape(3, 1, 1)
    arrs: list[np.ndarray] = []
    for fr in frames:
        im = fr.convert("RGB")
        if im.size != (img_size, img_size):
            im = im.resize((img_size, img_size), Image.Resampling.BICUBIC)
        a = np.asarray(im, dtype=np.float32) / 255.0
        a = np.transpose(a, (2, 0, 1))
        a = (a - m) / s
        arrs.append(a)
    return torch.from_numpy(np.stack(arrs, axis=0))


def load_deployed_bundle(
    bundle_dir: Path,
    *,
    device: str | torch.device = "cpu",
) -> tuple[MultiFrameEmojiClassifier, dict[str, Any], dict[str, Any]]:
    """Load exported (`model.safetensors`, `config.json`, `vocab.json`) bundle for local inference."""
    from safetensors.torch import load_file

    bundle_dir = Path(bundle_dir)
    config_path = bundle_dir / "config.json"
    vocab_path = bundle_dir / "vocab.json"
    weights_path = bundle_dir / "model.safetensors"

    for p in (config_path, vocab_path, weights_path):
        if not p.is_file():
            raise FileNotFoundError(f"Missing model bundle file: {p}")

    config = json.loads(config_path.read_text(encoding="utf-8"))
    vocab = json.loads(vocab_path.read_text(encoding="utf-8"))

    model = MultiFrameEmojiClassifier(
        backbone_name=str(config["backbone_name"]),
        num_classes=int(config["num_classes"]),
        num_frames=int(config.get("num_frames", DEFAULT_NUM_FRAMES)),
        img_size=int(config.get("img_size", DEFAULT_IMG_SIZE)),
        pretrained=False,
        dropout=float(config.get("dropout", 0.3)),
        temporal_heads=int(config.get("temporal_heads", 4)),
        temporal_layers=int(config.get("temporal_layers", 1)),
    )
    state_dict = load_file(str(weights_path), device=str(device))
    model.load_state_dict(state_dict, strict=True)
    model.to(device)
    model.eval()
    return model, config, vocab

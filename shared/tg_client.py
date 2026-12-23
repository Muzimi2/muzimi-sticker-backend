"""Telegram Bot API client for sticker-pack management, channel publishing & extensible bot actions.

Per AGENTS.md and pack/AGENTS.md:
- Supports sticker-set management, channel publishing to @muzimi2 (gated by human final review /
  --dry-run default at CLI/UI callers), and future bot capabilities via `call_method()`.
- Bot tokens are never printed, logged, or leaked in error strings.
"""

from __future__ import annotations

import json
import mimetypes
from pathlib import Path
import time
from typing import Any

import httpx

from shared.env import redact_secret


class TelegramApiError(RuntimeError):
    """Raised when Telegram Bot API returns ok=false or HTTP failure."""

    def __init__(self, method: str, description: str, error_code: int | None = None) -> None:
        self.method = method
        self.description = description
        self.error_code = error_code
        super().__init__(f"Telegram Bot API {method} failed ({error_code}): {description}")


class TelegramStickerBotClient:
    """Extensible Telegram Bot API HTTP client with retry, backoff, and strict token redaction."""

    def __init__(
        self,
        bot_token: str,
        *,
        api_base: str = "https://api.telegram.org",
        timeout_s: float = 60.0,
        max_retries: int = 4,
        http_client: httpx.Client | None = None,
    ) -> None:
        token = bot_token.strip()
        if not token:
            raise ValueError("TG_BOT_TOKEN must not be empty")
        self._token = token
        self._api_base = api_base.rstrip("/")
        self._timeout_s = timeout_s
        self._max_retries = max_retries
        self._external_client = http_client

    def call_method(
        self,
        method: str,
        *,
        data: dict[str, Any] | None = None,
        files: dict[str, tuple[str, bytes, str]] | None = None,
    ) -> Any:
        """Invoke any Telegram Bot API method with retry, 429 handling, and token redaction."""
        method_clean = method.strip()
        if not method_clean or "/" in method_clean or "?" in method_clean:
            raise ValueError(f"Invalid Telegram Bot API method name: {method!r}")

        url = f"{self._api_base}/bot{self._token}/{method_clean}"
        last_err: Exception | None = None

        for attempt in range(1, self._max_retries + 1):
            try:
                if self._external_client is not None:
                    resp = self._external_client.post(url, data=data, files=files, timeout=self._timeout_s)
                else:
                    with httpx.Client(timeout=self._timeout_s) as client:
                        resp = client.post(url, data=data, files=files)

                payload: dict[str, Any]
                try:
                    payload = resp.json()
                except Exception:
                    payload = {"ok": False, "error_code": resp.status_code, "description": resp.text[:300]}

                if payload.get("ok"):
                    return payload.get("result")

                error_code = payload.get("error_code") or resp.status_code
                description = redact_secret(str(payload.get("description") or "unknown error"), self._token)
                params = payload.get("parameters") or {}
                retry_after = params.get("retry_after")

                if error_code == 429 and retry_after and attempt < self._max_retries:
                    time.sleep(float(retry_after) + 1.0)
                    continue
                if error_code in (500, 502, 503, 504) and attempt < self._max_retries:
                    time.sleep(min(15.0, 2.0**attempt))
                    continue

                raise TelegramApiError(method_clean, description, error_code=int(error_code) if error_code else None)
            except TelegramApiError:
                raise
            except Exception as exc:
                safe_msg = redact_secret(str(exc), self._token)
                last_err = TelegramApiError(method_clean, safe_msg)
                if attempt < self._max_retries:
                    time.sleep(min(10.0, 1.5**attempt))
        raise last_err or TelegramApiError(method_clean, "request failed")

    def _call(
        self,
        method: str,
        *,
        data: dict[str, Any] | None = None,
        files: dict[str, tuple[str, bytes, str]] | None = None,
    ) -> Any:
        return self.call_method(method, data=data, files=files)

    def get_me(self) -> dict[str, Any]:
        return dict(self._call("getMe"))

    def get_sticker_set(self, name: str) -> dict[str, Any] | None:
        """Return StickerSet dict if it exists, or None if Telegram reports STICKERSET_INVALID."""
        try:
            return dict(self._call("getStickerSet", data={"name": name}))
        except TelegramApiError as exc:
            if exc.error_code == 400 and "STICKERSET_INVALID" in exc.description.upper():
                return None
            raise

    def create_new_video_sticker_set(
        self,
        *,
        user_id: int,
        name: str,
        title: str,
        first_webm_path: Path,
        emoji_list: list[str],
        keywords: list[str] | None = None,
    ) -> bool:
        """Create a new regular video sticker set containing the first WebM sticker."""
        sticker_obj: dict[str, Any] = {
            "sticker": "attach://sticker_0",
            "format": "video",
            "emoji_list": emoji_list,
        }
        if keywords:
            sticker_obj["keywords"] = keywords

        result = self._call(
            "createNewStickerSet",
            data={
                "user_id": str(int(user_id)),
                "name": name,
                "title": title,
                "stickers": json.dumps([sticker_obj], ensure_ascii=False),
                "sticker_type": "regular",
            },
            files={
                "sticker_0": (first_webm_path.name, first_webm_path.read_bytes(), "video/webm"),
            },
        )
        return bool(result)

    def add_video_sticker_to_set(
        self,
        *,
        user_id: int,
        name: str,
        webm_path: Path,
        emoji_list: list[str],
        keywords: list[str] | None = None,
    ) -> bool:
        """Append one video WebM sticker to an existing sticker set."""
        sticker_obj: dict[str, Any] = {
            "sticker": "attach://sticker_file",
            "format": "video",
            "emoji_list": emoji_list,
        }
        if keywords:
            sticker_obj["keywords"] = keywords

        result = self._call(
            "addStickerToSet",
            data={
                "user_id": str(int(user_id)),
                "name": name,
                "sticker": json.dumps(sticker_obj, ensure_ascii=False),
            },
            files={
                "sticker_file": (webm_path.name, webm_path.read_bytes(), "video/webm"),
            },
        )
        return bool(result)

    def set_sticker_emoji_list(self, sticker_file_id: str, emoji_list: list[str]) -> bool:
        return bool(
            self._call(
                "setStickerEmojiList",
                data={
                    "sticker": sticker_file_id,
                    "emoji_list": json.dumps(emoji_list, ensure_ascii=False),
                },
            )
        )

    def set_sticker_keywords(self, sticker_file_id: str, keywords: list[str]) -> bool:
        return bool(
            self._call(
                "setStickerKeywords",
                data={
                    "sticker": sticker_file_id,
                    "keywords": json.dumps(keywords, ensure_ascii=False),
                },
            )
        )

    def set_sticker_position_in_set(self, sticker_file_id: str, position: int) -> bool:
        return bool(
            self._call(
                "setStickerPositionInSet",
                data={"sticker": sticker_file_id, "position": str(int(position))},
            )
        )

    def set_sticker_set_title(self, name: str, title: str) -> bool:
        """Update the title of an existing bot-owned sticker set."""
        return bool(
            self._call(
                "setStickerSetTitle",
                data={"name": name, "title": title},
            )
        )

    def delete_sticker_from_set(self, sticker_file_id: str) -> bool:
        return bool(self._call("deleteStickerFromSet", data={"sticker": sticker_file_id}))

    def set_sticker_set_thumbnail(
        self,
        *,
        name: str,
        user_id: int,
        thumbnail_path: Path,
        thumb_format: str = "static",
    ) -> bool:
        mime = "video/webm" if thumb_format == "video" else "image/webp"
        return bool(
            self._call(
                "setStickerSetThumbnail",
                data={
                    "name": name,
                    "user_id": str(int(user_id)),
                    "format": thumb_format,
                },
                files={
                    "thumbnail": (thumbnail_path.name, thumbnail_path.read_bytes(), mime),
                },
            )
        )

    # --- Channel & Chat Publishing Methods (gated by human final review at caller level) ---

    def get_chat(self, chat_id: str | int) -> dict[str, Any]:
        """Fetch chat/channel metadata (useful for preflight verification)."""
        return dict(self.call_method("getChat", data={"chat_id": str(chat_id)}))

    def send_message(
        self,
        chat_id: str | int,
        text: str,
        *,
        parse_mode: str | None = "HTML",
        disable_web_page_preview: bool = False,
        disable_notification: bool = False,
        reply_markup: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Send a text message to a channel or chat."""
        payload: dict[str, Any] = {
            "chat_id": str(chat_id),
            "text": text,
            "disable_web_page_preview": "true" if disable_web_page_preview else "false",
            "disable_notification": "true" if disable_notification else "false",
        }
        if parse_mode:
            payload["parse_mode"] = parse_mode
        if reply_markup is not None:
            payload["reply_markup"] = json.dumps(reply_markup, ensure_ascii=False)
        return dict(self.call_method("sendMessage", data=payload))

    def send_photo(
        self,
        chat_id: str | int,
        photo_path: Path,
        *,
        caption: str = "",
        parse_mode: str | None = "HTML",
        disable_notification: bool = False,
        reply_markup: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Send a local image file with optional caption to a channel or chat."""
        mime = mimetypes.guess_type(photo_path.name)[0] or "image/png"
        payload: dict[str, Any] = {
            "chat_id": str(chat_id),
            "disable_notification": "true" if disable_notification else "false",
        }
        if caption:
            payload["caption"] = caption
            if parse_mode:
                payload["parse_mode"] = parse_mode
        if reply_markup is not None:
            payload["reply_markup"] = json.dumps(reply_markup, ensure_ascii=False)
        return dict(
            self.call_method(
                "sendPhoto",
                data=payload,
                files={"photo": (photo_path.name, photo_path.read_bytes(), mime)},
            )
        )

    def send_media_group(
        self,
        chat_id: str | int,
        photo_paths: list[Path],
        *,
        caption: str = "",
        parse_mode: str | None = "HTML",
        disable_notification: bool = False,
    ) -> list[dict[str, Any]]:
        """Send 2..10 local photos as a single Telegram media album (caption attached to photo 0)."""
        if not (2 <= len(photo_paths) <= 10):
            raise ValueError(f"sendMediaGroup requires 2..10 photos, got {len(photo_paths)}")
        media_items: list[dict[str, Any]] = []
        files: dict[str, tuple[str, bytes, str]] = {}
        for idx, p in enumerate(photo_paths):
            field = f"media_{idx}"
            mime = mimetypes.guess_type(p.name)[0] or "image/png"
            files[field] = (p.name, p.read_bytes(), mime)
            item: dict[str, Any] = {"type": "photo", "media": f"attach://{field}"}
            if idx == 0 and caption:
                item["caption"] = caption
                if parse_mode:
                    item["parse_mode"] = parse_mode
            media_items.append(item)

        payload: dict[str, Any] = {
            "chat_id": str(chat_id),
            "media": json.dumps(media_items, ensure_ascii=False),
            "disable_notification": "true" if disable_notification else "false",
        }
        res = self.call_method("sendMediaGroup", data=payload, files=files)
        return [dict(m) for m in (res or [])]

    def send_animation(
        self,
        chat_id: str | int,
        animation_path: Path,
        *,
        caption: str = "",
        parse_mode: str | None = "HTML",
        width: int | None = None,
        height: int | None = None,
        duration: int | None = None,
        disable_notification: bool = False,
        reply_markup: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Send a silent looping MP4/GIF animation via Telegram sendAnimation."""
        mime = mimetypes.guess_type(animation_path.name)[0] or "video/mp4"
        payload: dict[str, Any] = {
            "chat_id": str(chat_id),
            "disable_notification": "true" if disable_notification else "false",
        }
        if caption:
            payload["caption"] = caption
            if parse_mode:
                payload["parse_mode"] = parse_mode
        if width is not None:
            payload["width"] = str(int(width))
        if height is not None:
            payload["height"] = str(int(height))
        if duration is not None:
            payload["duration"] = str(int(duration))
        if reply_markup is not None:
            payload["reply_markup"] = json.dumps(reply_markup, ensure_ascii=False)
        return dict(
            self.call_method(
                "sendAnimation",
                data=payload,
                files={"animation": (animation_path.name, animation_path.read_bytes(), mime)},
            )
        )

    def send_video(
        self,
        chat_id: str | int,
        video_path: Path,
        *,
        caption: str = "",
        parse_mode: str | None = "HTML",
        supports_streaming: bool = True,
        disable_notification: bool = False,
        reply_markup: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Send a local MP4 video file to a channel or chat."""
        mime = mimetypes.guess_type(video_path.name)[0] or "video/mp4"
        payload: dict[str, Any] = {
            "chat_id": str(chat_id),
            "supports_streaming": "true" if supports_streaming else "false",
            "disable_notification": "true" if disable_notification else "false",
        }
        if caption:
            payload["caption"] = caption
            if parse_mode:
                payload["parse_mode"] = parse_mode
        if reply_markup is not None:
            payload["reply_markup"] = json.dumps(reply_markup, ensure_ascii=False)
        return dict(
            self.call_method(
                "sendVideo",
                data=payload,
                files={"video": (video_path.name, video_path.read_bytes(), mime)},
            )
        )

    def send_sticker(
        self,
        chat_id: str | int,
        sticker: str | Path,
        *,
        disable_notification: bool = False,
    ) -> dict[str, Any]:
        """Send a sticker by file_id or local .webm/.webp file."""
        payload: dict[str, Any] = {
            "chat_id": str(chat_id),
            "disable_notification": "true" if disable_notification else "false",
        }
        if isinstance(sticker, Path):
            mime = mimetypes.guess_type(sticker.name)[0] or "video/webm"
            return dict(
                self.call_method(
                    "sendSticker",
                    data=payload,
                    files={"sticker": (sticker.name, sticker.read_bytes(), mime)},
                )
            )
        payload["sticker"] = str(sticker)
        return dict(self.call_method("sendSticker", data=payload))

    def delete_message(self, chat_id: str | int, message_id: int) -> bool:
        """Delete a message sent by the bot in a chat or channel."""
        return bool(
            self.call_method(
                "deleteMessage",
                data={"chat_id": str(chat_id), "message_id": str(int(message_id))},
            )
        )


# General alias for Stage 4 channel publishing & future bot features
TelegramBotClient = TelegramStickerBotClient

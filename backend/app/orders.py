"""Orders source interface.

v1 ships only NullOrdersSource: it reports "not connected" and never returns or fabricates
order data. A future OrderAppOrdersSource (manager-only) would implement the same interface.
"""
from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any


class OrdersSource(ABC):
    name: str = "abstract"

    @property
    @abstractmethod
    def connected(self) -> bool: ...

    @abstractmethod
    def status(self) -> dict[str, Any]: ...


class NullOrdersSource(OrdersSource):
    name = "null"

    @property
    def connected(self) -> bool:
        return False

    def status(self) -> dict[str, Any]:
        return {"connected": False, "source": self.name, "message": "orders not connected"}


def make_orders_source(name: str) -> OrdersSource:
    if (name or "null").strip().lower() == "null":
        return NullOrdersSource()
    raise ValueError(f"unknown ECVT_ORDERS_SOURCE {name!r}; only 'null' is available in v1")

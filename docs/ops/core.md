# Core ops (`ops.list`, `sensors.list`, `sensor.read`)

Built-in introspection and generic sensor ops registered by `client.CoreOpsModule` (`CoreOpsModule.java`).
They work with both built-in modules and external modules installed via the `open-crafter:modules`
Fabric entrypoint.

Python: `client.ops_list()` and `client.sensors` (`opencrafter.sensors.Sensors`).

| Op | Thread affinity | Args | Result |
|---|---|---|---|
| `ops.list` | `ANY` | – | `[str]` — sorted list of all registered op names |
| `sensors.list` | `ANY` | – | `[str]` — sorted list of all registered sensor names |
| `sensor.read` | `MAIN` | `names`?: `[str]` (default: all registered sensors) | `{<sensor name>: <reading>, ...}` |

## `ops.list` (`ThreadAffinity.ANY`)

Returns the live sorted list of all op names registered in `HandlerRegistry`. Unlike `hello.ops`
(cached on connect as `client.ops`), this queries the registry directly.

Python: `client.ops_list()`.

## `sensors.list` (`ThreadAffinity.ANY`)

Returns the sorted list of all non-visual sensor names registered in `SensorRegistry` (e.g. `["status"]`).

Python: `client.sensors.list()`.

## `sensor.read` (`ThreadAffinity.MAIN`)

Reads one or more registered sensors on the game main thread and returns a map keyed by sensor name.

- `names` (optional list of strings): specific sensors to read. If omitted, every registered sensor
  is read and included in the result map.
- Fails with `IllegalArgumentException` (`ok: false`, `"Unknown sensor: <name>"`) if any requested
  name is not registered.

Python (`client.sensors.read(...)`):

- `client.sensors.read()` → `dict` of all registered sensors (`sensor.read {}`).
- `client.sensors.read("status")` → that single sensor's reading directly (unwraps `result["status"]`).
- `client.sensors.read(["status"])` → `dict` keyed by the requested sensor names.

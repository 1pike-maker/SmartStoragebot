# SmartStorageBot (Fabric starter)

This project is a starter implementation of a nearby chest/barrel scanner and category sorter.

## Important version note
The supplied dependency properties are pinned to Minecraft **1.21.1** because Fabric/Yarn artifact coordinates for 1.21.11 must be verified against the current Fabric release metadata before compiling. Do not rename the version to 1.21.11 blindly. Update `minecraft_version`, `yarn_mappings`, `loader_version`, and `fabric_api_version` together to a published matching set.

## Commands
- `/storage scan` — scan chests and barrels within 16 blocks horizontally and ±4 vertical blocks.
- `/storage status` — report the last scan.
- `/storage sort` — re-scan and sort stacks into containers that already contain the corresponding category.
- `/storage stop` — clear stored scan snapshot (no background task is running).

## Build
Install JDK 21 and Gradle, then run:
`gradle build`

The jar is produced in `build/libs/`.

## Limitations of this starter
- It is a category-based inventory sorter, not a walking humanoid bot.
- It only sees loaded chests/barrels within the configured scan box.
- Category detection uses item-id heuristics and is intentionally conservative.
- It does not create labels or assign empty chests.
- For production use, add double-chest handling, container access checks, server-side scheduled batches, robust transaction rollback, and a configurable radius.

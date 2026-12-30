import type { Route } from "../router";
import { routes as account } from "./account";
import { routes as admin } from "./admin";
import { routes as backup } from "./backup";
import { routes as checkout } from "./checkout";
import { routes as inventory } from "./inventory";
import { routes as link } from "./link";
import { routes as moderation } from "./moderation";
import { routes as players } from "./players";
import { routes as shop } from "./shop";
import { routes as signin } from "./signin";

export const routes: Route[] = [...account, ...admin, ...backup, ...checkout, ...inventory, ...link, ...moderation, ...players, ...shop, ...signin];

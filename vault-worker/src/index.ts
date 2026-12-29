import { discordEndpoints } from "./discord";
import { makeWorker } from "./worker";

export { VaultDO } from "./vault";
export default makeWorker(() => discordEndpoints);

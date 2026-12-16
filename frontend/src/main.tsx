import * as ReactDOMClient from "react-dom/client";
import App from "./App";
import { installApiRetry } from "./lib/apiRetry";
import "./styles/input.css";
import "./styles/globals.css";
import "./styles/refinements.css";
import "./styles/match-tabs-polish.css";
import "./styles/mobile-match-fixes.css";
import "./styles/insights.css";
import "./styles/compact-header.css";
import "./styles/head-to-head.css";
import "./styles/flatten.css";
import "./styles/kill-feed.css";

installApiRetry();

ReactDOMClient.createRoot(document.getElementById("root")!).render(<App/>);

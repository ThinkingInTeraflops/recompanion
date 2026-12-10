package com.recompanion.app

object Config {
    /**
     * Where the app fetches the latest catalog.json. The scheduled workflow in
     * .github/workflows/catalog.yml keeps that file current. If this is blank or
     * unreachable, the app uses the copy bundled in assets/.
     */
    const val CATALOG_URL = "https://raw.githubusercontent.com/ThinkingInTeraflops/recompanion/main/catalog/catalog.json"
}

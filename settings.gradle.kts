rootProject.name = "johnstone-backtester"

// johnstone: the backtesting engine and its command line.
// clark: the shadow runner, which runs the same strategies on a Kafka feed (it depends on johnstone).
include("johnstone", "clark")

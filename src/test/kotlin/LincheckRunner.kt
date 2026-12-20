import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import kotlin.reflect.KClass

internal fun runLincheck(
    testClass: KClass<*>,
    useStress: Boolean,
    modelInvocations: Int = 100,
    checkProgress: Boolean = false,
    scenarios: LincheckSettings.ScenarioGeneration.() -> Unit,
) {
    val settings = LincheckSettings {
        if (useStress) stress() else modelChecking { checkObstructionFreedom = checkProgress }
        scenarioGeneration {
            invocationsPerScenario = if (useStress) 10_000 else modelInvocations
            scenarios()
        }
    }
    Lincheck.runConcurrentTest(settings, testClass)
}

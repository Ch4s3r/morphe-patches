package app.ch4s3r.patches.getcards

const val ENTER_CODE_MESSAGE = "Authenticator-Code (6 Ziffern):"
const val WRONG_CODE_MESSAGE = "Falscher Code. Authenticator-Code (6 Ziffern):"

private val loginErrorHandler =
    Regex("""if\((\w+)\)return this\.twoFactor\.handleLoginError\(\1,(\w+)=>this\.retryWithToken\(\2\)\)""")

fun addAuthenticatorCodePrompt(script: String): String =
    loginErrorHandler.replace(script) { handler -> authenticatorCodePrompt(handler.groupValues[1]) + handler.value }

private fun authenticatorCodePrompt(loginError: String): String {
    val codeMissing = """$loginError.error==="no-2fa-code""""
    val codeWrong = """$loginError.error==="invalid-2fa-code""""
    return "if($loginError&&($codeMissing||$codeWrong)){" +
        """const authenticatorCode=window.prompt($codeWrong?"$WRONG_CODE_MESSAGE":"$ENTER_CODE_MESSAGE");""" +
        """if(authenticatorCode&&authenticatorCode.trim())return void this.retryWithToken(authenticatorCode.replace(/\s+/g,""))}"""
}

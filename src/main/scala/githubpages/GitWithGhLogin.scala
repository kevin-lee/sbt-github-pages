package githubpages

/** @author Kevin Lee
  * @since 2026-12-28
  */
private[githubpages] object GitWithGhLogin {

  /** The start of a Git command that gets the login from `gh` only for this command.
    * `gh auth setup-git` would change the global Git configuration.
    *
    *   - `credential.interactive=false`: Git fails when there is no login, and does not ask the user for one.
    *   - `credential.helper=`: Git ignores the credential helpers in the configuration of the user.
    *     So it also does not save the login from `gh` in them.
    */
  val command: List[String] =
    List(
      "git",
      "-c",
      "credential.interactive=false",
      "-c",
      "credential.helper=",
      "-c",
      "credential.helper=!gh auth git-credential",
    )

}

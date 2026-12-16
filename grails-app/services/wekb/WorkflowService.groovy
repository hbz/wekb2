package wekb

import grails.gorm.transactions.Transactional
import grails.plugin.springsecurity.SpringSecurityService
import grails.web.mapping.LinkGenerator
import groovyx.gpars.GParsPool
import wekb.auth.User
import wekb.auth.UserRole
import wekb.helper.RCConstants
import wekb.helper.RDStore
import wekb.system.SavedSearch
import wekb.utils.ServerUtils

import java.util.concurrent.ExecutorService

@Transactional
class WorkflowService {

    AccessService accessService
    AutoUpdatePackagesService autoUpdatePackagesService
    DeletionService deletionService
    ExecutorService executorService
    LinkGenerator grailsLinkGenerator
    SpringSecurityService springSecurityService

    List availableActions(String domainClassName) {
        switch (domainClassName) {
            case CuratoryGroup.class.name:
                if (springSecurityService.currentUser.isAdmin()) {
                    [
                            [code: 'workFlowSetStatus::Deleted', label: 'Mark the Curatory Group as deleted', message: '', onlyAdmin: true],
                            [code: 'workFlowSetStatus::Removed', label: 'Remove Curatory Group', message: '', onlyAdmin: true]
                    ]
                }else{
                    []
                }
                break
            case IdentifierNamespace.class.name:
                if (springSecurityService.currentUser.isAdmin()) {
                    [
                            [code: 'workFlowMethod::deleteIdentifierNamespace', label: 'Delete Namespace', message: '', onlyAdmin: true],
                    ]
                }else{
                    []
                }
                break
            case Identifier.class.name:
                if (springSecurityService.currentUser.isAdmin()) {
                    [
                            [code: 'workFlowMethod::deleteIdentifier', label: 'Delete Identifier', message: '', onlyAdmin: true],
                    ]
                }else{
                    []
                }
                break
            case KbartSource.class.name:
                [
                        [code: 'objectMethod::deleteSoft', label: 'Mark the Source as deleted', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Removed', label: 'Remove Source', message: '', onlyAdmin: false, group: 1]
                ]
                break
            case Org.class.name:
                [
                        [code: 'workFlowSetStatus::Deleted', label: 'Mark the Provider as deleted', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Retired', label: 'Mark the Provider as retired', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Current', label: 'Mark the Provider as current', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Removed', label: 'Remove Provider', message: '', onlyAdmin: true, group: 2]
                ]
                break
            case Package.class.name:
                [
                        [code: 'objectMethod::currentWithTipps', label: 'Mark the package as current (with all Titles)', message: '', onlyAdmin: false, group: 2],
                        [code: 'objectMethod::deleteSoft', label: 'Mark the package as deleted (with all Titles)', message: '', onlyAdmin: false, group: 2],
                        [code: 'objectMethod::retireWithTipps', label: 'Mark the package as retired (with all Titles)', message: '', onlyAdmin: false, group: 2],
                        [code: 'objectMethod::removeOnlyTipps', modalID: 'removeOnlyTipps', label: 'Remove all Titles', message: '', onlyAdmin: false, group: 5],
                        [code: 'objectMethod::removeOnlyDeletedTipps', modalID: 'removeOnlyDeletedTipps', label: 'Remove only deleted Titles', message: '', onlyAdmin: false, group: 4],
                        [code: 'objectMethod::removeWithTipps', modalID: 'removeWithTipps', label: 'Remove the package (with all Titles)', message: '', onlyAdmin: false, group: 6],

                        [code: 'workFlowMethod::expungeRemovedTipps', modalID: 'expungeRemovedTipps', label: 'Remove all removed Titles hard from system', message: '', onlyAdmin: true, group: 7],

                        [code: 'workFlowMethod::manualKbartImport', label: 'Manual KBART Import', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowMethod::updatePackageAllTitlesFromKbartSource', label: 'Trigger KBART Update (all Titles)', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowMethod::updatePackageAllTitlesFromKbartSourceAdmin', label: 'Trigger KBART Update (all Titles) ADMIN', message: '', onlyAdmin: true, group: 1]
                ]
                break
            case Platform.class.name:
                if (springSecurityService.currentUser.isAdmin()) {
                    [
                            [code: 'workFlowSetStatus::Deleted', label: 'Mark the Platform as deleted', message: '', onlyAdmin: true, group: 1],
                            [code: 'workFlowSetStatus::Removed', label: 'Remove Platform', message: '', onlyAdmin: true, group: 1]
                    ]
                }else{
                    []
                }
                break
            case TitleInstancePackagePlatform.class.name:
                [
                        [code: 'workFlowSetStatus::Retired', label: 'Mark the title as retired', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Deleted', label: 'Mark the title as deleted', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Removed', label: 'Remove the title', message: '', onlyAdmin: false, group: 2],
                        [code: 'workFlowSetStatus::Expected', label: 'Mark the title as expected', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowSetStatus::Current', label: 'Mark the title as current', message: '', onlyAdmin: false, group: 1],
                        [code: 'workFlowMethod::deletedHardTipp', label: 'Remove hard from system', message: '', onlyAdmin: true, group: 3],
                ]
                break
            case User.class.name:
                if (springSecurityService.currentUser.isAdmin()) {
                    [
                            [code: 'workFlowMethod::deleteUser', label: 'Delete', message: '', onlyAdmin: true, group: 1],
                    ]
                }else{
                    []
                }
                break

            case Vendor.class.name:
                if (springSecurityService.currentUser.isAdmin()) {
                    [
                            [code: 'workFlowSetStatus::Deleted', label: 'Mark the Library Supplier as deleted', message: '', onlyAdmin: true, group: 1],
                            [code: 'workFlowSetStatus::Current', label: 'Mark the Library Supplier as current', message: '', onlyAdmin: true, group: 1],
                            [code: 'workFlowSetStatus::Removed', label: 'Remove Library Supplier', message: '', onlyAdmin: true, group: 2]
                    ]
                } else {
                    []
                }
                break
            default:
                []
                break
        }
    }

    List availableActionsWithModal(String domainClassName) {
        switch (domainClassName) {
            case Package.class.name:
                [
                        [modalID: 'removeOnlyDeletedTipps', code: 'objectMethod::removeOnlyDeletedTipps', label: 'Remove only deleted Titles', info: 'You are about to permanently remove all deleted titles from your package. Are you sure you want to continue?'],
                        [modalID: 'removeOnlyTipps', code: 'objectMethod::removeOnlyTipps', label: 'Remove all Titles', info: 'You are about to permanently remove all titles from your package. Are you sure you want to continue?'],
                        [modalID: 'removeWithTipps', code: 'objectMethod::removeWithTipps', label: 'Remove the package (with all Titles)', info: 'You are about to permanently remove all titles from your package. Are you sure you want to continue?'],
                ]
                break
            default:
                []
                break
        }
    }

    def processAction(result, params) {
        log.info("processAction -> result: ${result}, params:" + params)
        result.objects_to_action.each {
            boolean editable = accessService.checkEditableObject(it, params)
            List availableActions = availableActions(it.class.name)
            Map selectedActionMap = [:]
            availableActions.each {
                if(result.selectedAction == it.code){
                    selectedActionMap = it
                }
            }

            if(selectedActionMap){
                if (selectedActionMap && selectedActionMap.onlyAdmin) {
                    if (springSecurityService.currentUser.isAdmin()) {
                        result = processSelectedAction(result, result.selectedAction, it)
                    }
                }else {
                    if (editable) {
                        result = processSelectedAction(result, result.selectedAction, it)
                    }
                }
            }

        }
        result
    }

    def processSelectedAction(def result, String action, def component) {
        List method_config = action.split(/\:\:/) as List

        switch (method_config[0]) {
            case "objectMethod":
                log.debug("objectMethod: ${method_config[1]}")
                log.debug("Component: ${component} (${component.class.name})")
                try {
                    // Just try and fire the method.
                    component.invokeMethod("${method_config[1]}", null)
                    // Save the object.
                    component.save(failOnError: true)
                }
                catch (Exception e) {
                    log.error("objectMethod: ${method_config[1]} -> " + e.message)
                    e.printStackTrace()
                }
                break
            case "workFlowSetStatus":
                log.debug("workFlowSetStatus: ${method_config[1]} for " + component )
                RefdataValue status_to_set = RefdataCategory.lookup(RCConstants.COMPONENT_STATUS, method_config[1])
                if (status_to_set) {
                    component.status = status_to_set
                    component.save()
                    log.debug("Updated status of components: ${component}")
                }
                break
            case "workFlowMethod":
                log.debug("workFlowMethod: ${method_config[1]}")
                result = this.invokeMethod("${method_config[1]}", component)
                break
        }
        result
    }

    private Map manualKbartImport(Package pkg) {
        Map result = [:]
        result.ref = grailsLinkGenerator.link(controller: 'package', action: 'kbartImport', id: pkg.id, absolute: true)
        result
    }

    private Map updatePackageAllTitlesFromKbartSource(Package pkg) {
        Map result = [:]
        result = updatePackageFromKbartSource(pkg)
        result
    }

    private Map updatePackageAllTitlesFromKbartSourceAdmin(Package pkg) {
        Map result = [:]
        if (!pkg) {
            result.error = "Unable to reference provided Package!"
            return result
        }

        final Long pkgID = pkg.id
        final String pkgName = pkg.name
        final String pkgOID = pkg.getOID()
        final String threadName = "uPFKS${pkgID}"

        log.info("updatePackageAllTitlesFromKbartSourceAdmin for Package ${pkgID}")

        if (!pkg.nominalPlatform) {
            result.error = "Please check the Platform by the package! No Platform set!"
        } else if (!(pkg.kbartSource?.url || pkg.kbartSource?.ftpServerUrl)) {
            result.error = "Please check the source for validity! Check URL or FTP SERVER URL"
        } else if (Thread.getAllStackTraces().keySet().any {
            it.name == threadName
        }) {
            result.error = "A package update is already in progress. Please wait until it has finished."
        } else {
            executorService.execute({
                Thread currentThread = Thread.currentThread()
                String originalThreadName = currentThread.name
                try {
                    currentThread.name = threadName
                    Package.withNewSession {
                        autoUpdatePackagesService.lookupForSuccessfullUpdate(pkgID)
                    }

                } catch (Exception e) {
                    log.error("Error by updatePackageAllTitlesFromKbartSourceAdmin for Package ${pkgID}", e)
                } finally {
                    currentThread.name = originalThreadName
                }
            })

            result.success = "The package update for Package '${pkgName}' was started. This runs in the background. When the update has gone through, you will see this on the Auto Update Info of the package tab."
        }

        result.ref = grailsLinkGenerator.link(controller: 'resource', action: 'show', id: pkgOID, absolute: true)

        return result
    }

    private Map updatePackageFromKbartSource(Package pkg) {
        Map result = [:]

        if (!pkg) {
            result.error = "Unable to reference provided Package!"
            return result
        }

        final Long pkgID = pkg.id
        final String pkgName = pkg.name
        final String pkgOID = pkg.getOID()
        final String threadName = "uPFKS${pkgID}"

        log.info("updatePackageFromKbartSource for Package ${pkgID}")

        if (!pkg.nominalPlatform) {
            result.error = "Please check the Platform by the package! No Platform set!"
        } else if (!(pkg.kbartSource?.url || pkg.kbartSource?.ftpServerUrl)) {
            result.error = "Please check the source for validity! Check URL or FTP SERVER URL"
        } else if (Thread.getAllStackTraces().keySet().any {
            it.name == threadName
        }) {
            result.error = "A package update is already in progress. Please wait until it has finished."
        } else {
            executorService.execute({
                Thread currentThread = Thread.currentThread()
                String originalThreadName = currentThread.name
                try {
                    currentThread.name = threadName
                    Package.withNewSession {
                        autoUpdatePackagesService.startAutoPackageUpdate(pkgID)
                    }

                } catch (Exception e) {
                    log.error("Error by updatePackageFromKbartSource for Package ${pkgID}", e)
                } finally {
                    currentThread.name = originalThreadName
                }
            })
            result.success = "The package update for Package '${pkgName}' was started. This runs in the background. When the update has gone through, you will see this on the Auto Update Info of the package tab."
        }

        result.ref = grailsLinkGenerator.link(controller: 'resource', action: 'show', id: pkgOID, absolute: true)

        return result
    }

    Map updateListOfPackageWithKbart(List<Package> packageList, List<CuratoryGroup> curatoryGroups) {
        Map result = [:]
        final List<Long> packageIDs = packageList.collect {it.id as Long}.unique()

        final String groupKey = curatoryGroups.collect {it.id}.join('_').take(7)

        final String threadName = "uOPWK${groupKey}"

        if (Thread.getAllStackTraces().keySet().any {
            it.name == threadName
        }) {
            result.error = "The package update for ${packageIDs.size()} packages is already running. Please wait until it has finished."
            return result
        }
        executorService.execute({
            Thread currentThread = Thread.currentThread()
            String originalThreadName = currentThread.name

            try {
                currentThread.name = threadName
                packageIDs.each { Long pkgID ->
                    try {
                        Package.withNewSession {
                            autoUpdatePackagesService.startAutoPackageUpdate(pkgID)
                        }
                    } catch (Exception e) {
                        log.error("Error by updateListOfPackageWithKbart for Package ${pkgID}", e)
                    }
                }
            } finally {
                currentThread.name = originalThreadName
            }
        })

        result.message = "The package update for ${packageIDs.size()} packages was started. This runs in the background."

        return result
    }

    private Map deleteIdentifierNamespace(IdentifierNamespace identifierNamespace) {
        Map result = [:]
        log.info("deleteIdentifierNamespace: ${identifierNamespace}..")
        if (!Identifier.findByNamespace(identifierNamespace) || !identifierNamespace.isHardData) {
            Identifier.findAllByNamespace(identifierNamespace).each { Identifier identifier ->
                identifier.delete()
            }
            identifierNamespace.delete()
        } else {
            result.error = "Identifier Namespace is linked with identifier or org or source or platform! Please unlink first!"
        }

        result.ref = grailsLinkGenerator.link(controller: 'resource', action: 'show', id: identifierNamespace.class.name+':'+identifierNamespace.id, absolute: true)
        result
    }

    private Map deleteIdentifier(Identifier identifier) {
        Map result = [:]
        log.info("deleteIdentifier: ${identifier}..")
        identifier.delete()

        result
    }

    private Map deleteUser(User user){
        log.info("Deleting user ${user.id} ..")
        Map result = [:]

        Long userID = user.id

        SavedSearch.executeUpdate("delete from SavedSearch where owner = :utd", [utd: user])
        UserRole.removeAll(user)
        CuratoryGroupUser.findAllByUser(user).each {
            it.delete()
        }

        log.info("Deleting user object ..")
        user.delete()

        log.info("Done")

        if(User.get(userID)){
            result.error = "User can not deleted!"
        }else {
            result.ref = grailsLinkGenerator.link(controller: "search", action: "componentSearch", params: [qbe: 'g:users'], absolute: true)
        }

        result

    }

    Map deletedHardTipp(TitleInstancePackagePlatform titleInstancePackagePlatform){
        Map result = [:]

        if(deletionService.expungeTipp(titleInstancePackagePlatform.id)){
            result.message = "Hard deletion was successful!"
        }else
        {
            result.error = "Hard deletion was not successful!"
        }

        result

    }

    Map expungeRemovedTipps(Package aPackage){
        Map result = [:]

        List<TitleInstancePackagePlatform> tipps = TitleInstancePackagePlatform.findAllByPkgAndStatus(aPackage, RDStore.KBC_STATUS_REMOVED)

        int countSuccess = 0
        int countFail = 0

        tipps.each {
            if(deletionService.expungeTipp(it.id)){
                countSuccess++
            }else
            {
                countFail++
            }
        }

        if(countSuccess > 0 && tipps.size() > 0 && countFail == 0 ){
            result.message = "Hard deletion of Removed Title was successful! ${countSuccess}/${tipps.size()}"
        }else if(countFail > 0 ){
            result.error = "Hard deletion of Removed Title was not successful! Success: ${countSuccess}/${tipps.size()} -> Fail: ${countFail}/${tipps.size()}"
        }

        result

    }


}
